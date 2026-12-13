package com.intrafleettech.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

class AuthTest extends IntegrationTest {

    private MvcResult loginRaw(String email, String password) throws Exception {
        return loginFrom("127.0.0.1", email, password);
    }

    private MvcResult loginFrom(String address, String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                })
                .content(json.writeValueAsString(Map.of("email", email, "password", password)))).andReturn();
    }

    /** A second administrator of the client: id, email, access token and refresh token. */
    private record Admin(long id, String email, String token, String refreshToken) {
    }

    private Admin secondAdmin(TenantFixture tenant) throws Exception {
        String email = "second" + unique() + "@tenant.test";
        long id = body(perform(post("/api/v1/users"), tenant.adminToken(), Map.of(
                "email", email, "displayName", "Second", "password", "second-admin-password", "role", "TENANT_ADMIN"))).get("id").asLong();
        JsonNode session = body(loginRaw(email, "second-admin-password"));
        return new Admin(id, email, session.get("accessToken").asText(), session.get("refreshToken").asText());
    }

    private MvcResult refreshRaw(String refreshToken) throws Exception {
        return perform(post("/api/v1/auth/refresh"), null, Map.of("refreshToken", refreshToken));
    }

    @Test
    void loginReturnsTokensAndMeDescribesTheUser() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        JsonNode login = body(loginRaw(tenant.adminEmail(), "tenant-admin-password"));
        assertThat(login.get("accessToken").asText()).isNotBlank();
        assertThat(login.get("refreshToken").asText()).hasSizeGreaterThanOrEqualTo(43);
        assertThat(login.get("user").get("role").asText()).isEqualTo("TENANT_ADMIN");

        JsonNode me = body(perform(get("/api/v1/me"), login.get("accessToken").asText()));
        assertThat(me.get("tenantId").asLong()).isEqualTo(tenant.tenantId());
        assertThat(me.get("email").asText()).isEqualTo(tenant.adminEmail());
        // Password hashes are Argon2id.
        String hash = systemDb.jdbc().sql("SELECT password_hash FROM app_user WHERE lower(email) = lower(:e)")
                .param("e", tenant.adminEmail()).query(String.class).single();
        assertThat(hash).startsWith("$argon2id$");
    }

    @Test
    void wrongPasswordAndUnknownEmailGiveTheSameAnswer() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        MvcResult wrong = loginRaw(tenant.adminEmail(), "not-the-password");
        MvcResult unknown = loginRaw("nobody" + unique() + "@nowhere.test", "whatever-password");
        assertThat(status(wrong)).isEqualTo(401);
        assertThat(status(unknown)).isEqualTo(401);
        assertThat(json.readTree(wrong.getResponse().getContentAsString()).get("detail").asText())
                .isEqualTo(json.readTree(unknown.getResponse().getContentAsString()).get("detail").asText());
    }

    @Test
    void fiveFailuresLockOutTheGuesserNotTheOwner() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        for (int i = 0; i < 5; i++) {
            assertThat(status(loginFrom("203.0.113.7", tenant.adminEmail(), "wrong-password-" + i))).isEqualTo(401);
        }
        assertThat(status(loginFrom("203.0.113.7", tenant.adminEmail(), "tenant-admin-password")))
                .as("the guessing address is refused even with the right password").isEqualTo(429);
        assertThat(status(loginFrom("198.51.100.20", tenant.adminEmail(), "tenant-admin-password")))
                .as("the owner, elsewhere, still gets in").isEqualTo(200);
        // An unknown email gets the same treatment, so the refusal does not reveal which emails exist.
        String nobody = "nobody" + unique() + "@tenant.test";
        for (int i = 0; i < 5; i++) {
            assertThat(status(loginFrom("203.0.113.8", nobody, "wrong-password-" + i))).isEqualTo(401);
        }
        assertThat(status(loginFrom("203.0.113.8", nobody, "whatever-password"))).isEqualTo(429);
    }

    @Test
    void accountLocksAfterManyFailuresFromEverywhere() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        // 50 wrong passwords from 13 addresses, four at a time (the account-wide count must not lose any).
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            java.util.List<java.util.concurrent.Callable<Integer>> guesses = new java.util.ArrayList<>();
            for (int i = 0; i < 50; i++) {
                int n = i;
                guesses.add(() -> status(loginFrom("203.0.114." + (n / 4), tenant.adminEmail(), "wrong-password-" + n)));
            }
            for (var guess : pool.invokeAll(guesses)) {
                assertThat(guess.get()).isEqualTo(401);
            }
        }
        assertThat(status(loginFrom("198.51.100.21", tenant.adminEmail(), "tenant-admin-password"))).as("locked").isEqualTo(401);
        systemDb.jdbc().sql("UPDATE app_user SET locked_until = now() - interval '1 second' WHERE lower(email) = lower(:e)")
                .param("e", tenant.adminEmail()).update();
        assertThat(status(loginFrom("198.51.100.21", tenant.adminEmail(), "tenant-admin-password"))).as("unlocked").isEqualTo(200);
    }

    @Test
    void aPasswordResetLiftsTheLock() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        Admin second = secondAdmin(tenant);
        systemDb.jdbc().sql("UPDATE app_user SET locked_until = now() + interval '10 minutes' WHERE id = :id")
                .param("id", second.id()).update();
        assertThat(status(loginRaw(second.email(), "second-admin-password"))).isEqualTo(401);
        body(perform(put("/api/v1/users/" + second.id()), tenant.adminToken(), Map.of(
                "displayName", "Second", "role", "TENANT_ADMIN", "status", "ACTIVE", "password", "a-brand-new-password")));
        assertThat(status(loginRaw(second.email(), "a-brand-new-password"))).isEqualTo(200);
    }

    @Test
    void aDemotedAdministratorCannotUseTheirOldToken() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        Admin rogue = secondAdmin(tenant);
        assertThat(status(perform(get("/api/v1/users"), rogue.token()))).isEqualTo(200);

        body(perform(put("/api/v1/users/" + rogue.id()), tenant.adminToken(), Map.of(
                "displayName", "Second", "role", "VIEWER", "status", "ACTIVE")));

        // The old token still has 15 minutes to run and says TENANT_ADMIN; it must be dead for everything.
        Map<String, Object> promoteMyself = Map.of("displayName", "Second", "role", "TENANT_ADMIN", "status", "ACTIVE");
        assertThat(status(perform(put("/api/v1/users/" + rogue.id()), rogue.token(), promoteMyself))).isEqualTo(401);
        assertThat(status(perform(get("/api/v1/vehicles"), rogue.token()))).isEqualTo(401);
        assertThat(status(refreshRaw(rogue.refreshToken()))).as("the session cannot be renewed either").isEqualTo(401);
        assertThat(systemDb.jdbc().sql("SELECT role FROM app_user WHERE id = :id").param("id", rogue.id()).query(String.class).single())
                .isEqualTo("VIEWER");
        // Logging in again gives a token with the new role.
        String viewer = login(rogue.email(), "second-admin-password");
        assertThat(status(perform(get("/api/v1/vehicles"), viewer))).isEqualTo(200);
        assertThat(status(perform(put("/api/v1/users/" + rogue.id()), viewer, promoteMyself))).isEqualTo(403);
    }

    @Test
    void disablingAUserOrSuspendingTheClientEndsLiveSessions() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        Admin second = secondAdmin(tenant);
        body(perform(put("/api/v1/users/" + second.id()), tenant.adminToken(), Map.of(
                "displayName", "Second", "role", "TENANT_ADMIN", "status", "DISABLED")));
        assertThat(status(perform(get("/api/v1/me"), second.token()))).isEqualTo(401);
        assertThat(status(refreshRaw(second.refreshToken()))).isEqualTo(401);

        assertThat(status(perform(get("/api/v1/vehicles"), tenant.adminToken()))).isEqualTo(200);
        body(perform(put("/api/v1/platform/tenants/" + tenant.tenantId()), platformToken(),
                Map.of("name", "Suspended " + unique(), "status", "SUSPENDED")));
        assertThat(status(perform(get("/api/v1/vehicles"), tenant.adminToken()))).isEqualTo(401);
    }

    @Test
    void aPasswordResetEndsTheUsersSessions() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        Admin second = secondAdmin(tenant);
        body(perform(put("/api/v1/users/" + second.id()), tenant.adminToken(), Map.of(
                "displayName", "Second", "role", "TENANT_ADMIN", "status", "ACTIVE", "password", "reset-by-the-admin-1")));
        assertThat(status(perform(get("/api/v1/me"), second.token()))).as("a stolen access token dies").isEqualTo(401);
        assertThat(status(refreshRaw(second.refreshToken()))).as("a stolen refresh token dies").isEqualTo(401);
        assertThat(status(loginRaw(second.email(), "second-admin-password"))).isEqualTo(401);
        assertThat(status(loginRaw(second.email(), "reset-by-the-admin-1"))).isEqualTo(200);
        // A change that touches neither password, role nor status leaves sessions alone.
        String token = login(second.email(), "reset-by-the-admin-1");
        body(perform(put("/api/v1/users/" + second.id()), tenant.adminToken(), Map.of(
                "displayName", "Renamed", "role", "TENANT_ADMIN", "status", "ACTIVE")));
        assertThat(status(perform(get("/api/v1/me"), token))).isEqualTo(200);
    }

    @Test
    void usersChangeTheirOwnPassword() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        Admin second = secondAdmin(tenant);
        assertThat(status(perform(post("/api/v1/me/password"), second.token(),
                Map.of("currentPassword", "not-my-password", "newPassword", "my-new-password-123")))).isEqualTo(400);
        MvcResult tooShort = perform(post("/api/v1/me/password"), second.token(),
                Map.of("currentPassword", "second-admin-password", "newPassword", "short-pw"));
        assertThat(status(tooShort)).isEqualTo(400);
        // The answer names the field and its rule, and does not repeat what was sent.
        assertThat(json.readTree(tooShort.getResponse().getContentAsString()).get("detail").asText())
                .startsWith("Not accepted: newPassword ").contains("12").doesNotContain("short-pw");
        assertThat(status(perform(post("/api/v1/me/password"), second.token(),
                Map.of("currentPassword", "second-admin-password", "newPassword", "my-new-password-123")))).isEqualTo(204);
        assertThat(status(perform(get("/api/v1/me"), second.token()))).as("old session ended").isEqualTo(401);
        assertThat(status(refreshRaw(second.refreshToken()))).isEqualTo(401);
        assertThat(status(loginRaw(second.email(), "second-admin-password"))).isEqualTo(401);
        assertThat(status(loginRaw(second.email(), "my-new-password-123"))).isEqualTo(200);
        // Platform staff can do the same (there is no other way to rotate the bootstrap password).
        assertThat(status(perform(post("/api/v1/me/password"), platformToken(),
                Map.of("currentPassword", "wrong-current-password", "newPassword", "another-password-123")))).isEqualTo(400);
    }

    @Test
    void aSessionEndsAtItsAbsoluteLimitHoweverOftenItIsRefreshed() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        String first = body(loginRaw(tenant.adminEmail(), "tenant-admin-password")).get("refreshToken").asText();
        String second = body(refreshRaw(first)).get("refreshToken").asText();
        systemDb.jdbc().sql("""
                        UPDATE refresh_token SET family_expires_at = now() - interval '1 second'
                        WHERE family_id = (SELECT family_id FROM refresh_token WHERE token_hash = :hash)""")
                .param("hash", TokenService.hash(second)).update();
        assertThat(status(refreshRaw(second))).isEqualTo(401);
    }

    @Test
    void oversizedBodiesAreRefusedUnread() throws Exception {
        String huge = "{\"email\":\"" + "a".repeat(300_000) + "@x.test\",\"password\":\"p\"}";
        assertThat(status(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(huge)).andReturn()))
                .isEqualTo(413);
        String longEmail = "a".repeat(300) + "@x.test";
        assertThat(status(loginRaw(longEmail, "whatever-password"))).isEqualTo(400);
    }

    @Test
    void refreshRotatesAndReuseRevokesTheWholeFamily() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        String first = body(loginRaw(tenant.adminEmail(), "tenant-admin-password")).get("refreshToken").asText();

        String second = body(refreshRaw(first)).get("refreshToken").asText();
        assertThat(second).isNotEqualTo(first);

        // The first token comes back (stolen copy): refused, and the family is revoked.
        assertThat(status(refreshRaw(first))).isEqualTo(401);
        assertThat(status(refreshRaw(second))).as("legitimate holder is cut off too").isEqualTo(401);

        String third = body(loginRaw(tenant.adminEmail(), "tenant-admin-password")).get("refreshToken").asText();
        assertThat(status(perform(post("/api/v1/auth/logout"), null, Map.of("refreshToken", third)))).isEqualTo(204);
        assertThat(status(refreshRaw(third))).isEqualTo(401);
    }

    @Test
    void disabledUsersAndSuspendedTenantsCannotLogIn() throws Exception {
        TenantFixture tenant = newTenant("Auth");
        String viewerEmail = "viewer" + unique() + "@tenant.test";
        long viewerId = body(perform(post("/api/v1/users"), tenant.adminToken(), Map.of(
                "email", viewerEmail, "displayName", "V", "password", "viewer-password-1", "role", "VIEWER"))).get("id").asLong();
        assertThat(status(loginRaw(viewerEmail, "viewer-password-1"))).isEqualTo(200);

        body(perform(put("/api/v1/users/" + viewerId), tenant.adminToken(), Map.of(
                "displayName", "V", "role", "VIEWER", "status", "DISABLED")));
        assertThat(status(loginRaw(viewerEmail, "viewer-password-1"))).isEqualTo(401);

        body(perform(put("/api/v1/platform/tenants/" + tenant.tenantId()), platformToken(),
                Map.of("name", "Suspended " + unique(), "status", "SUSPENDED")));
        assertThat(status(loginRaw(tenant.adminEmail(), "tenant-admin-password"))).isEqualTo(401);
    }

    @Test
    void requestsWithoutAValidTokenAreRefused() throws Exception {
        assertThat(status(perform(get("/api/v1/vehicles"), null))).isEqualTo(401);
        assertThat(status(perform(get("/api/v1/vehicles"), "not-a-token"))).isEqualTo(401);
        String token = platformToken();
        String tampered = token.substring(0, token.length() - 4) + (token.endsWith("AAAA") ? "BBBB" : "AAAA");
        assertThat(status(perform(get("/api/v1/me"), tampered))).isEqualTo(401);
        assertThat(status(perform(get("/actuator/health"), null))).isEqualTo(200);
        // Internal paths other than the Traccar forward endpoint are closed.
        assertThat(status(perform(post("/internal/anything"), null))).isIn(401, 403);
        assertThat(status(perform(post("/internal/anything"), token))).isEqualTo(403);
    }
}
