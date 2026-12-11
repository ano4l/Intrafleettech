package com.intrafleettech.auth;

import com.intrafleettech.config.IftProperties;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class LoginRateLimiterTest {

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-09T10:00:05Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static LoginRateLimiter limiter(Clock clock) {
        IftProperties properties = new IftProperties(null, null, null, null,
                new IftProperties.Auth("x", Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofDays(90), 5, 50,
                        Duration.ofMinutes(15), 3),
                null, null, null, null);
        return new LoginRateLimiter(properties, clock);
    }

    @Test
    void failuresBlockAKeyForTheLockoutWindow() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = limiter(clock);
        for (int i = 0; i < 4; i++) {
            limiter.failed("a@x|1.2.3.4");
        }
        assertThat(limiter.blocked("a@x|1.2.3.4")).isFalse();
        limiter.failed("a@x|1.2.3.4");
        assertThat(limiter.blocked("a@x|1.2.3.4")).isTrue();
        assertThat(limiter.blocked("a@x|5.6.7.8")).as("the same account from elsewhere").isFalse();
        clock.now = clock.now.plus(Duration.ofMinutes(14));
        assertThat(limiter.blocked("a@x|1.2.3.4")).isTrue();
        clock.now = clock.now.plus(Duration.ofMinutes(2));
        assertThat(limiter.blocked("a@x|1.2.3.4")).as("window over").isFalse();
        limiter.failed("a@x|1.2.3.4");
        assertThat(limiter.blocked("a@x|1.2.3.4")).as("a new window starts at one").isFalse();
        for (int i = 0; i < 4; i++) {
            limiter.failed("b@x|1.2.3.4");
        }
        limiter.succeeded("b@x|1.2.3.4");
        limiter.failed("b@x|1.2.3.4");
        assertThat(limiter.blocked("b@x|1.2.3.4")).as("a success clears the count").isFalse();
    }

    @Test
    void memoryStaysBoundedUnderAFloodOfKeys() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = limiter(clock);
        for (int i = 0; i < 120_000; i++) {
            limiter.tryAcquire("ip:" + i);
            limiter.failed("x" + i + "@x|1.2.3.4");
        }
        assertThat(limiter.tryAcquire("ip:new")).isTrue();
    }

    @Test
    void ipv6ClientsAreKeyedByTheirNetwork() {
        assertThat(LoginRateLimiter.source("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(LoginRateLimiter.source("2001:db8:1:2:aaaa:bbbb:cccc:dddd"))
                .isEqualTo(LoginRateLimiter.source("2001:db8:1:2::1"))
                .isNotEqualTo(LoginRateLimiter.source("2001:db8:1:3::1"));
        assertThat(LoginRateLimiter.source("::ffff:203.0.113.7")).isEqualTo(LoginRateLimiter.source("203.0.113.7"));
        assertThat(LoginRateLimiter.source(null)).isEqualTo("null");
    }

    @Test
    void limitsEachKeyPerMinute() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = limiter(clock);
        assertThat(limiter.tryAcquire("ip:1")).isTrue();
        assertThat(limiter.tryAcquire("ip:1")).isTrue();
        assertThat(limiter.tryAcquire("ip:1")).isTrue();
        assertThat(limiter.tryAcquire("ip:1")).isFalse();
        assertThat(limiter.tryAcquire("ip:2")).as("other keys unaffected").isTrue();
        clock.now = clock.now.plusSeconds(60);
        assertThat(limiter.tryAcquire("ip:1")).as("next minute").isTrue();
    }
}
