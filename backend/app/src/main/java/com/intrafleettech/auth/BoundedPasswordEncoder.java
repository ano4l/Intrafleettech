package com.intrafleettech.auth;

import com.intrafleettech.api.ApiException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Limits how many password hashes are computed at once. Argon2id needs 16 MiB per hash and requests run on virtual
 * threads, so without a limit a burst of logins (which needs no account) could exhaust the heap and take ingest
 * down with it. Callers beyond the limit wait briefly, then get "too many requests".
 */
public final class BoundedPasswordEncoder implements PasswordEncoder {

    private final PasswordEncoder delegate;
    private final Semaphore permits;

    public BoundedPasswordEncoder(PasswordEncoder delegate, int concurrency) {
        this.delegate = delegate;
        this.permits = new Semaphore(concurrency, true);
    }

    @Override
    public String encode(CharSequence rawPassword) {
        return bounded(() -> delegate.encode(rawPassword));
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        return bounded(() -> delegate.matches(rawPassword, encodedPassword));
    }

    @Override
    public boolean upgradeEncoding(String encodedPassword) {
        return delegate.upgradeEncoding(encodedPassword);
    }

    private <T> T bounded(Supplier<T> work) {
        try {
            if (!permits.tryAcquire(10, TimeUnit.SECONDS)) {
                throw ApiException.tooManyRequests("The server is busy; try again in a moment");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.tooManyRequests("The server is busy; try again in a moment");
        }
        try {
            return work.get();
        } finally {
            permits.release();
        }
    }
}
