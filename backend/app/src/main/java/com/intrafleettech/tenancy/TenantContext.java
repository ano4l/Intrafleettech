package com.intrafleettech.tenancy;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * The client (tenant) the current thread acts for. Taken from the signed login token ("tid" claim), or from an
 * explicit {@link #callAs} scope for background work and tests. Never taken from request parameters or from
 * anything a tracker sends (progress.md decision D6).
 */
public final class TenantContext {

    public static final String TENANT_CLAIM = "tid";

    private static final ThreadLocal<Long> OVERRIDE = new ThreadLocal<>();

    private TenantContext() {
    }

    public static Optional<Long> currentTenantId() {
        Long override = OVERRIDE.get();
        if (override != null) {
            return Optional.of(override);
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwt) {
            Object claim = jwt.getToken().getClaims().get(TENANT_CLAIM);
            if (claim instanceof Number number) {
                return Optional.of(number.longValue());
            }
        }
        return Optional.empty();
    }

    public static long requireTenantId() {
        return currentTenantId().orElseThrow(() -> new AccessDeniedException("No tenant in the current context"));
    }

    public static <T> T callAs(long tenantId, Supplier<T> work) {
        Long previous = OVERRIDE.get();
        OVERRIDE.set(tenantId);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                OVERRIDE.remove();
            } else {
                OVERRIDE.set(previous);
            }
        }
    }

    public static void runAs(long tenantId, Runnable work) {
        callAs(tenantId, () -> {
            work.run();
            return null;
        });
    }
}
