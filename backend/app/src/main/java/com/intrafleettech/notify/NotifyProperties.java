package com.intrafleettech.notify;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Alerts for a client's users ({@code ift.notify.*}).
 *
 * @param maxAge      an event or visit older than this when it is stored is not news (a tracker that was out of
 *                    coverage delivers its records late); at most three days, which is what the queue keeps
 * @param quietPeriod no second alert of the same kind for the same vehicle within this time (overspeed, harsh
 *                    driving and driver-tag alerts only)
 * @param keep        alerts older than this are deleted
 */
@ConfigurationProperties(prefix = "ift.notify")
public record NotifyProperties(Duration maxAge, Duration quietPeriod, Duration keep) {

    static final Duration QUEUE_KEEPS = Duration.ofDays(3);

    public NotifyProperties {
        maxAge = maxAge == null || maxAge.isNegative() || maxAge.isZero() ? Duration.ofHours(12) : maxAge;
        if (maxAge.compareTo(QUEUE_KEEPS) > 0) {
            maxAge = QUEUE_KEEPS;
        }
        quietPeriod = quietPeriod == null || quietPeriod.isNegative() ? Duration.ofMinutes(5) : quietPeriod;
        keep = keep == null || keep.compareTo(Duration.ofDays(1)) < 0 ? Duration.ofDays(90) : keep;
    }
}
