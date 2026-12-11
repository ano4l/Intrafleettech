package com.intrafleettech.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "ift")
public record IftProperties(
        Db db,
        Traccar traccar,
        Ingest ingest,
        Gateway gateway,
        Auth auth,
        Bootstrap bootstrap,
        Cors cors,
        Processing processing,
        Commands commands
) {

    public record Db(String url, String appPassword, String systemPassword) {
    }

    public record Traccar(String dbUrl, String dbPassword, String apiUrl, String apiEmail, String apiPassword) {
    }

    /**
     * @param forwardConcurrency forwarded positions written at the same time; the rest get 503 and Traccar retries.
     *                           Keep it below the system pool size so logins, platform staff and the tailer still
     *                           get connections during a backlog flush.
     */
    public record Ingest(String sharedSecret, Tailer tailer, int forwardConcurrency) {
    }

    public record Tailer(boolean enabled, Duration interval, Duration lag, int overlap, int batchSize) {
    }

    public record Gateway(Duration syncInterval) {
    }

    /**
     * @param rewindQuiet     a tracker must have been quiet this long before late positions rewind it (a backlog
     *                        arrives in bursts)
     * @param rewindMaxWait   the longest a late position waits for that quiet; a tracker that never goes quiet
     *                        (it reports more often than {@code rewindQuiet}) is rewound after this long
     * @param offlineAfter    silence after which a tracker is OFFLINE, unless the tracker has its own value
     * @param workers         trackers processed at the same time; keep it small, each uses a system connection
     * @param checkpointEvery device time between saved states; a rewind replays at most this much extra
     * @param pageSize        positions read per query while folding
     */
    public record Processing(boolean enabled, Duration rewindQuiet, Duration rewindMaxWait, Duration offlineAfter,
                             int workers,
                             Duration checkpointEvery, int pageSize) {
    }

    /**
     * @param refreshTokenTtl     how long a session survives without being used
     * @param sessionTtl          how long a session lasts at most, however often it is used
     * @param maxFailedLogins     wrong passwords from one address before that address is refused for this account
     * @param accountLockFailures wrong passwords from all addresses together before the account itself is locked
     * @param lockout             how long either refusal lasts, and the window in which failures are counted
     */
    public record Auth(
            String jwtSecret,
            Duration accessTokenTtl,
            Duration refreshTokenTtl,
            Duration sessionTtl,
            int maxFailedLogins,
            int accountLockFailures,
            Duration lockout,
            int loginAttemptsPerMinute
    ) {
    }

    /** True for the placeholder values of deploy/.env.example, which must never be accepted as real secrets. */
    public static boolean isPlaceholder(String secret) {
        return secret != null && secret.trim().toLowerCase().startsWith("change-me");
    }

    public record Bootstrap(String adminEmail, String adminPassword) {
    }

    public record Cors(String allowedOrigin) {
    }

    /**
     * Text commands to trackers (progress.md P5-5).
     *
     * @param allowed       command words staff may send; anything else is refused. Output switching and vehicle
     *                      control commands must stay off this list during the pilot
     * @param defaultExpiry how long a command waits for its tracker to connect when the caller gives no time
     * @param maxExpiry     the longest a caller may ask for
     * @param replyTimeout  how long a sent command waits for the tracker's reply before the next one may go
     * @param maxQueued     commands that may wait for one tracker at a time
     */
    public record Commands(java.util.List<String> allowed, Duration defaultExpiry, Duration maxExpiry,
                           Duration replyTimeout, int maxQueued) {
    }
}
