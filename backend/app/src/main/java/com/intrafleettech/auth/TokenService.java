package com.intrafleettech.auth;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import com.intrafleettech.tenancy.TenantContext;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * Issues short-lived signed access tokens (HS256) and opaque refresh tokens.
 * Access token claims: sub = user id, tid = tenant id (absent for platform staff), role, email, ver = the user's
 * token version.
 *
 * <p>A token is checked against the user's row on every request: it stops working at once when the user is disabled,
 * their client is suspended, or their role or password changes (which raises the token version). The signature alone
 * would keep such a token alive until it expires, long enough for a demoted administrator to promote themselves
 * again.
 */
@Component
public class TokenService {

    public static final String ISSUER = "intrafleettech";
    public static final String ROLE_CLAIM = "role";
    public static final String EMAIL_CLAIM = "email";
    public static final String VERSION_CLAIM = "ver";

    private static final OAuth2Error REVOKED = new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN,
            "The session has ended; log in again", null);

    private final SystemDb db;
    private final SecretKey key;
    private final NimbusJwtEncoder encoder;
    private final IftProperties.Auth settings;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public TokenService(IftProperties properties, Clock clock, SystemDb db) {
        this.settings = properties.auth();
        this.clock = clock;
        this.db = db;
        String secret = settings.jwtSecret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("IFT_JWT_SECRET must be at least 32 bytes");
        }
        if (IftProperties.isPlaceholder(secret)) {
            throw new IllegalStateException("IFT_JWT_SECRET still has its placeholder value from .env.example; "
                    + "generate a random one (deploy/make-env)");
        }
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    public JwtDecoder decoder() {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(ISSUER), this::stillCurrent));
        return decoder;
    }

    private record LiveUser(String role, String status, int tokenVersion, String tenantStatus) {
    }

    /** The user must still be active, in an active client, with the role and token version the token was issued for. */
    private OAuth2TokenValidatorResult stillCurrent(Jwt jwt) {
        long userId;
        try {
            userId = Long.parseLong(jwt.getSubject());
        } catch (RuntimeException e) {
            return OAuth2TokenValidatorResult.failure(REVOKED);
        }
        Optional<LiveUser> user = db.jdbc().sql("""
                        SELECT u.role, u.status, u.token_version, t.status AS tenant_status
                        FROM app_user u LEFT JOIN tenant t ON t.id = u.tenant_id WHERE u.id = :id""")
                .param("id", userId)
                .query((rs, n) -> new LiveUser(rs.getString("role"), rs.getString("status"), rs.getInt("token_version"),
                        rs.getString("tenant_status")))
                .optional();
        boolean current = user.isPresent()
                && "ACTIVE".equals(user.get().status())
                && (user.get().tenantStatus() == null || "ACTIVE".equals(user.get().tenantStatus()))
                && user.get().role().equals(jwt.getClaimAsString(ROLE_CLAIM))
                && jwt.getClaim(VERSION_CLAIM) instanceof Number version && version.intValue() == user.get().tokenVersion();
        return current ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(REVOKED);
    }

    public IssuedAccessToken accessToken(long userId, Long tenantId, Role role, String email, int tokenVersion) {
        Instant now = clock.instant();
        Instant expires = now.plus(settings.accessTokenTtl());
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(Long.toString(userId))
                .issuedAt(now)
                .expiresAt(expires)
                .claim(ROLE_CLAIM, role.name())
                .claim(EMAIL_CLAIM, email)
                .claim(VERSION_CLAIM, tokenVersion);
        if (tenantId != null) {
            claims.claim(TenantContext.TENANT_CLAIM, tenantId);
        }
        String token = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
        return new IssuedAccessToken(token, expires);
    }

    /** A new random refresh token: 256 bits, URL-safe. Store only its hash. */
    public String newRefreshToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static byte[] hash(String refreshToken) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(refreshToken.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public record IssuedAccessToken(String token, Instant expiresAt) {
    }
}
