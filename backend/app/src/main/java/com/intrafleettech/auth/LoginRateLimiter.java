package com.intrafleettech.auth;

import com.intrafleettech.config.IftProperties;
import org.springframework.stereotype.Component;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Two brakes on password guessing, both in memory:
 * <ul>
 *   <li>attempts per minute for a key (the client address);</li>
 *   <li>failures in the lockout window for a key (an email together with the address it was tried from). Counting
 *       per source means someone guessing a victim's password from elsewhere locks out only themselves; the
 *       account-wide lock in {@link AuthService} needs ten times as many failures.</li>
 * </ul>
 * Correct for a single backend instance; move to a shared store when a second instance runs (progress.md, Phase 8
 * scale steps).
 */
@Component
public class LoginRateLimiter {

    private static final int MAX_KEYS = 50_000;

    private final int limitPerMinute;
    private final int maxFailures;
    private final long failureWindowMillis;
    private final Clock clock;
    private final Map<String, Window> attempts = new ConcurrentHashMap<>();
    private final Map<String, Window> failures = new ConcurrentHashMap<>();

    public LoginRateLimiter(IftProperties properties, Clock clock) {
        this.limitPerMinute = properties.auth().loginAttemptsPerMinute();
        this.maxFailures = properties.auth().maxFailedLogins();
        this.failureWindowMillis = properties.auth().lockout().toMillis();
        this.clock = clock;
    }

    /** Records an attempt; returns false when the key is over its limit for the current minute. */
    public boolean tryAcquire(String key) {
        long now = clock.millis();
        long minute = now / 60_000 * 60_000;
        bound(attempts, now, 60_000);
        Window window = attempts.compute(key, (k, current) ->
                current == null || current.start() != minute ? new Window(minute, 1) : new Window(minute, current.count() + 1));
        return window.count() <= limitPerMinute;
    }

    /** True when the key has reached the failure limit within the lockout window. */
    public boolean blocked(String key) {
        Window window = failures.get(key);
        return window != null && window.count() >= maxFailures && clock.millis() - window.start() < failureWindowMillis;
    }

    public void failed(String key) {
        long now = clock.millis();
        bound(failures, now, failureWindowMillis);
        failures.compute(key, (k, current) ->
                current == null || now - current.start() >= failureWindowMillis ? new Window(now, 1) : new Window(current.start(), current.count() + 1));
    }

    public void succeeded(String key) {
        failures.remove(key);
    }

    /** Keeps memory bounded whatever is thrown at the login endpoint. */
    private static void bound(Map<String, Window> windows, long now, long lifetimeMillis) {
        if (windows.size() < MAX_KEYS) {
            return;
        }
        windows.entrySet().removeIf(entry -> now - entry.getValue().start() >= lifetimeMillis);
        if (windows.size() >= MAX_KEYS) {
            windows.clear();
        }
    }

    /**
     * The key for a client address. An IPv6 client controls a whole /64, so the last 64 bits are dropped; otherwise
     * every request could come from a "new" address.
     */
    public static String source(String address) {
        if (address == null || address.indexOf(':') < 0 || !address.matches("[0-9a-fA-F:.]{2,45}")) {
            return String.valueOf(address);
        }
        try {
            InetAddress parsed = InetAddress.getByName(address); // a literal: no name lookup
            if (parsed instanceof Inet6Address v6) {
                return HexFormat.of().formatHex(v6.getAddress(), 0, 8) + "::/64";
            }
            return parsed.getHostAddress(); // an IPv4 address written as IPv6
        } catch (Exception e) {
            // not an address literal: use it as it is
        }
        return address;
    }

    private record Window(long start, int count) {
    }
}
