package com.intrafleettech.auth;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * Login, token refresh and logout. Runs on the system datasource: at login there is no tenant yet.
 *
 * <p>Refresh tokens rotate on every use and belong to a family started at login. Presenting a token that was already
 * used or revoked revokes the whole family, which cuts off a stolen copy as well as the original. A family ends
 * after {@code session-ttl} whatever happens, and at once when the user's password, role or status changes (the
 * token version no longer matches).
 *
 * <p>Password guessing is slowed in three layers: attempts per minute per client address; failures per account and
 * address (the guesser locks out only themselves); and failures per account from everywhere, counted in the database,
 * which locks the account. Only the last can be used to keep a victim out, and it needs ten times the failures.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final String INVALID = "Invalid email or password";

    private final SystemDb db;
    private final TokenService tokens;
    private final PasswordEncoder passwords;
    private final LoginRateLimiter rateLimiter;
    private final IftProperties.Auth settings;
    private final Clock clock;
    /** Compared against when the email is unknown, so response time does not reveal which emails exist. */
    private final String dummyHash;

    public AuthService(SystemDb db, TokenService tokens, PasswordEncoder passwords, LoginRateLimiter rateLimiter,
                       IftProperties properties, Clock clock) {
        this.db = db;
        this.tokens = tokens;
        this.passwords = passwords;
        this.rateLimiter = rateLimiter;
        this.settings = properties.auth();
        this.clock = clock;
        this.dummyHash = passwords.encode("not-a-real-password-" + UUID.randomUUID());
    }

    public record UserView(long id, Long tenantId, String tenantName, String email, String displayName, Role role) {
    }

    public record TokenPair(String accessToken, Instant accessTokenExpiresAt, String refreshToken, UserView user) {
    }

    private record UserRow(long id, Long tenantId, String email, String displayName, String passwordHash, Role role,
                           String status, OffsetDateTime lockedUntil, String tenantStatus, int tokenVersion,
                           String tenantName) {
    }

    public TokenPair login(String email, String password, String clientAddress) {
        String normalized = email == null ? "" : email.trim().toLowerCase();
        String source = LoginRateLimiter.source(clientAddress);
        String attempt = normalized + "|" + source;
        if (!rateLimiter.tryAcquire("ip:" + source)) {
            throw ApiException.tooManyRequests("Too many login attempts; wait a minute and try again");
        }
        if (rateLimiter.blocked(attempt)) {
            // The same answer whether or not the email exists.
            throw ApiException.tooManyRequests("Too many failed logins; wait " + settings.lockout().toMinutes()
                    + " minutes and try again");
        }
        Optional<UserRow> found = findUserByEmail(normalized);
        if (found.isEmpty()) {
            passwords.matches(password, dummyHash);
            rateLimiter.failed(attempt);
            throw ApiException.unauthorized(INVALID);
        }
        UserRow user = found.get();
        Instant now = clock.instant();
        boolean locked = user.lockedUntil() != null && user.lockedUntil().toInstant().isAfter(now);
        boolean matches = passwords.matches(password, user.passwordHash());
        if (locked) {
            throw ApiException.unauthorized(INVALID);
        }
        if (!matches) {
            rateLimiter.failed(attempt);
            recordFailure(user, now);
            throw ApiException.unauthorized(INVALID);
        }
        if (!isActive(user)) {
            throw ApiException.unauthorized(INVALID);
        }
        rateLimiter.succeeded(attempt);
        db.jdbc().sql("""
                        UPDATE app_user SET failed_logins = 0, failed_since = NULL, locked_until = NULL, last_login_at = :now
                        WHERE id = :id""")
                .param("now", at(now)).param("id", user.id()).update();
        return issue(user, UUID.randomUUID(), now, now.plus(settings.sessionTtl()));
    }

    /**
     * Changes the caller's own password and ends all their sessions, this one included.
     */
    public void changePassword(long userId, String currentPassword, String newPassword) {
        if (!rateLimiter.tryAcquire("password:" + userId)) {
            throw ApiException.tooManyRequests("Too many attempts; wait a minute and try again");
        }
        UserRow user = findUserById(userId).orElseThrow(() -> ApiException.notFound("User"));
        if (!passwords.matches(currentPassword, user.passwordHash())) {
            throw ApiException.badRequest("The current password is wrong");
        }
        String hash = passwords.encode(newPassword);
        db.tx().executeWithoutResult(status -> {
            db.jdbc().sql("""
                            UPDATE app_user SET password_hash = :hash, token_version = token_version + 1,
                                   failed_logins = 0, failed_since = NULL, locked_until = NULL
                            WHERE id = :id""")
                    .param("hash", hash).param("id", userId).update();
            db.jdbc().sql("UPDATE refresh_token SET revoked_at = :now WHERE user_id = :id AND revoked_at IS NULL")
                    .param("now", at(clock.instant())).param("id", userId).update();
        });
        log.info("User {} changed their password; all their sessions are ended", userId);
    }

    private record StoredRefreshToken(long id, long userId, UUID family, OffsetDateTime expiresAt, OffsetDateTime revokedAt,
                                      int tokenVersion, OffsetDateTime familyExpiresAt) {
    }

    /** Either a new token pair or the reason for refusing. Refusals are returned, not thrown, so writes commit. */
    private record RefreshOutcome(TokenPair pair, String refusal) {
    }

    public TokenPair refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw ApiException.unauthorized("Invalid refresh token");
        }
        RefreshOutcome outcome = db.tx().execute(status -> rotate(refreshToken));
        if (outcome == null || outcome.pair() == null) {
            throw ApiException.unauthorized(outcome == null ? "Invalid refresh token" : outcome.refusal());
        }
        return outcome.pair();
    }

    private RefreshOutcome rotate(String refreshToken) {
        Instant now = clock.instant();
        Optional<StoredRefreshToken> found = db.jdbc().sql("""
                        SELECT id, user_id, family_id, expires_at, revoked_at, token_version, family_expires_at
                        FROM refresh_token WHERE token_hash = :hash FOR UPDATE""")
                .param("hash", TokenService.hash(refreshToken))
                .query((rs, n) -> new StoredRefreshToken(rs.getLong("id"), rs.getLong("user_id"),
                        rs.getObject("family_id", UUID.class), rs.getObject("expires_at", OffsetDateTime.class),
                        rs.getObject("revoked_at", OffsetDateTime.class), rs.getInt("token_version"),
                        rs.getObject("family_expires_at", OffsetDateTime.class)))
                .optional();
        if (found.isEmpty()) {
            return new RefreshOutcome(null, "Invalid refresh token");
        }
        StoredRefreshToken stored = found.get();
        if (stored.revokedAt() != null) {
            // A used or revoked token came back: assume it was stolen and cut off the whole family.
            log.warn("Refresh token reuse detected for user {}; revoking token family {}", stored.userId(), stored.family());
            revokeFamily(stored.family(), now);
            return new RefreshOutcome(null, "Refresh token already used; please log in again");
        }
        if (stored.expiresAt().toInstant().isBefore(now) || !stored.familyExpiresAt().toInstant().isAfter(now)) {
            return new RefreshOutcome(null, "Refresh token expired");
        }
        db.jdbc().sql("UPDATE refresh_token SET revoked_at = :now WHERE id = :id")
                .param("now", at(now)).param("id", stored.id()).update();
        Optional<UserRow> user = findUserById(stored.userId()).filter(this::isActive);
        if (user.isEmpty()) {
            return new RefreshOutcome(null, "Account is not active");
        }
        if (user.get().tokenVersion() != stored.tokenVersion()) {
            // Password, role or status changed since this session began.
            revokeFamily(stored.family(), now);
            return new RefreshOutcome(null, "The session has ended; log in again");
        }
        return new RefreshOutcome(issue(user.get(), stored.family(), now, stored.familyExpiresAt().toInstant()), null);
    }

    public void logout(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return;
        }
        db.jdbc().sql("SELECT family_id FROM refresh_token WHERE token_hash = :hash")
                .param("hash", TokenService.hash(refreshToken))
                .query(UUID.class).optional()
                .ifPresent(family -> revokeFamily(family, clock.instant()));
    }

    public UserView me(long userId) {
        return findUserById(userId).map(AuthService::view).orElseThrow(() -> ApiException.notFound("User"));
    }

    private TokenPair issue(UserRow user, UUID family, Instant now, Instant familyExpires) {
        TokenService.IssuedAccessToken access = tokens.accessToken(user.id(), user.tenantId(), user.role(), user.email(),
                user.tokenVersion());
        String refresh = tokens.newRefreshToken();
        Instant expires = now.plus(settings.refreshTokenTtl());
        db.jdbc().sql("""
                        INSERT INTO refresh_token (user_id, family_id, token_hash, expires_at, token_version, family_expires_at)
                        VALUES (:user, :family, :hash, :expires, :version, :familyExpires)""")
                .param("user", user.id())
                .param("family", family)
                .param("hash", TokenService.hash(refresh))
                .param("expires", at(expires.isBefore(familyExpires) ? expires : familyExpires))
                .param("version", user.tokenVersion())
                .param("familyExpires", at(familyExpires))
                .update();
        return new TokenPair(access.token(), access.expiresAt(), refresh, view(user));
    }

    /**
     * Counts a wrong password against the account, in one statement so parallel guesses cannot slip past the count.
     * Failures older than the lockout window no longer count.
     */
    private void recordFailure(UserRow user, Instant now) {
        int failures = db.jdbc().sql("""
                        UPDATE app_user SET
                            failed_logins = CASE WHEN failed_since IS NULL OR failed_since < :windowStart THEN 1
                                                 ELSE failed_logins + 1 END,
                            failed_since  = CASE WHEN failed_since IS NULL OR failed_since < :windowStart THEN :now
                                                 ELSE failed_since END
                        WHERE id = :id RETURNING failed_logins""")
                .param("windowStart", at(now.minus(settings.lockout())))
                .param("now", at(now))
                .param("id", user.id())
                .query(Integer.class).single();
        if (failures >= settings.accountLockFailures()) {
            log.warn("Locking account {} after {} failed logins", user.id(), failures);
            db.jdbc().sql("UPDATE app_user SET failed_logins = 0, failed_since = NULL, locked_until = :until WHERE id = :id")
                    .param("until", at(now.plus(settings.lockout()))).param("id", user.id()).update();
        }
    }

    private void revokeFamily(UUID family, Instant now) {
        db.jdbc().sql("UPDATE refresh_token SET revoked_at = :now WHERE family_id = :family AND revoked_at IS NULL")
                .param("now", at(now)).param("family", family).update();
    }

    private boolean isActive(UserRow user) {
        return "ACTIVE".equals(user.status()) && (user.tenantId() == null || "ACTIVE".equals(user.tenantStatus()));
    }

    private Optional<UserRow> findUserByEmail(String email) {
        return db.jdbc().sql(USER_SELECT + " WHERE lower(u.email) = :email").param("email", email)
                .query(AuthService::mapUser).optional();
    }

    private Optional<UserRow> findUserById(long id) {
        return db.jdbc().sql(USER_SELECT + " WHERE u.id = :id").param("id", id)
                .query(AuthService::mapUser).optional();
    }

    private static final String USER_SELECT = """
            SELECT u.id, u.tenant_id, u.email, u.display_name, u.password_hash, u.role, u.status,
                   u.locked_until, t.status AS tenant_status, u.token_version, t.name AS tenant_name
            FROM app_user u LEFT JOIN tenant t ON t.id = u.tenant_id""";

    private static UserRow mapUser(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new UserRow(rs.getLong("id"), rs.getObject("tenant_id", Long.class), rs.getString("email"),
                rs.getString("display_name"), rs.getString("password_hash"), Role.valueOf(rs.getString("role")),
                rs.getString("status"), rs.getObject("locked_until", OffsetDateTime.class),
                rs.getString("tenant_status"), rs.getInt("token_version"), rs.getString("tenant_name"));
    }

    private static UserView view(UserRow user) {
        return new UserView(user.id(), user.tenantId(), user.tenantName(), user.email(), user.displayName(), user.role());
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
