package com.intrafleettech.auth;

import com.intrafleettech.tenancy.TenantContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Optional;

/** The authenticated user, read from the verified login token. */
public record CurrentUser(long userId, Optional<Long> tenantId, Role role, String email) {

    public static CurrentUser get() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken token)) {
            throw new AccessDeniedException("Not authenticated");
        }
        Jwt jwt = token.getToken();
        Object tenant = jwt.getClaims().get(TenantContext.TENANT_CLAIM);
        return new CurrentUser(
                Long.parseLong(jwt.getSubject()),
                tenant instanceof Number number ? Optional.of(number.longValue()) : Optional.empty(),
                Role.valueOf(jwt.getClaimAsString(TokenService.ROLE_CLAIM)),
                jwt.getClaimAsString(TokenService.EMAIL_CLAIM));
    }
}
