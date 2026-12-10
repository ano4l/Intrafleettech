package com.intrafleettech.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.codec.Imei;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Helpers shared by all tests that run the full application against the test database. */
public abstract class ApiTestSupport {

    private static final AtomicLong SEQUENCE = new AtomicLong(System.nanoTime() % 1_000_000);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
    }

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected SystemDb systemDb;

    /** A unique suffix so tests never collide on unique columns. */
    protected static long unique() {
        return SEQUENCE.incrementAndGet();
    }

    /** A valid, unique IMEI (Luhn check digit included). */
    protected static String newImei() {
        return Imei.withCheckDigit(String.format("35630704%06d", unique() % 1_000_000));
    }

    protected String login(String email, String password) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("email", email, "password", password))))
                .andReturn();
        if (result.getResponse().getStatus() != 200) {
            throw new AssertionError("login failed for " + email + ": HTTP " + result.getResponse().getStatus()
                    + " " + result.getResponse().getContentAsString());
        }
        return json.readTree(result.getResponse().getContentAsString()).get("accessToken").asText();
    }

    protected String platformToken() throws Exception {
        return login(TestDatabase.ADMIN_EMAIL, TestDatabase.ADMIN_PASSWORD);
    }

    public record TenantFixture(long tenantId, String adminEmail, String adminToken) {
    }

    /** A new client with one TENANT_ADMIN, logged in. */
    protected TenantFixture newTenant(String name) throws Exception {
        String platform = platformToken();
        long tenantId = body(perform(post("/api/v1/platform/tenants"), platform,
                Map.of("name", name + " " + unique()))).get("id").asLong();
        String email = "admin" + unique() + "@tenant.test";
        perform(post("/api/v1/platform/tenants/" + tenantId + "/users"), platform, Map.of(
                "email", email, "displayName", "Admin", "password", "tenant-admin-password", "role", "TENANT_ADMIN"));
        return new TenantFixture(tenantId, email, login(email, "tenant-admin-password"));
    }

    /** Creates a user with the given role in the tenant and returns its token. */
    protected String newUserToken(TenantFixture tenant, String role) throws Exception {
        String email = role.toLowerCase() + unique() + "@tenant.test";
        perform(post("/api/v1/users"), tenant.adminToken(), Map.of(
                "email", email, "displayName", role, "password", "user-password-123", "role", role));
        return login(email, "user-password-123");
    }

    protected MvcResult perform(MockHttpServletRequestBuilder request, String token, Object body) throws Exception {
        if (token != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return mvc.perform(request).andReturn();
    }

    protected MvcResult perform(MockHttpServletRequestBuilder request, String token) throws Exception {
        return perform(request, token, null);
    }

    protected JsonNode body(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status >= 300) {
            throw new AssertionError("HTTP " + status + ": " + result.getResponse().getContentAsString());
        }
        String content = result.getResponse().getContentAsString();
        return content.isEmpty() ? json.nullNode() : json.readTree(content);
    }

    protected static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }
}
