package com.intrafleettech.ops;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Settings of the platform's own alerts (progress.md P6-4). Every limit has a default, so an empty block is valid.
 *
 * @param enabled          whether the checks run in the background
 * @param environment      named in every message, so a test stack cannot be mistaken for production
 * @param webhookUrl       where alerts are sent; empty means they are only logged and shown to staff
 * @param webhookFormat    {@code ntfy} (plain text with Title and Priority headers) or {@code json}
 *                         ({@code {"text": ...}}, understood by Slack-style incoming webhooks)
 * @param webhookToken     sent as a bearer token when set (a protected ntfy topic)
 * @param repeat           how often an alert that is still firing is reported again
 * @param silence          no record from any tracker for this long, while some were expected, is an outage
 * @param expectedWindow   a tracker is expected to report if its newest record arrived within this time and had
 *                         the ignition on or the vehicle moving
 * @param minExpected      how many such trackers it takes; raise it when the fleet is large enough that one truck
 *                         driving out of coverage should not page anyone
 * @param processingLag    records waiting this long to be turned into trips and events
 * @param tailerStalled    the reconciliation job has not completed a run for this long
 * @param missesClearAfter the "forwarder missed records" alert ends after this long without a new miss
 * @param diskPercent      disk use at which to alert
 * @param diskPath         a path on the disk to watch; inside a container "/" is on the host's Docker disk
 * @param backupExpected   whether a nightly backup is supposed to run here (production only)
 * @param backupMaxAge     the newest good backup may be this old
 * @param tlsHost          the public web name whose certificate is watched; empty means no check
 * @param tlsConnect       {@code host:port} to connect to for that check; default the name itself on 443
 * @param certificateDays  alert when the certificate has fewer days left (the proxy renews 30 days ahead)
 */
@ConfigurationProperties(prefix = "ift.alerts")
public record AlertProperties(
        Boolean enabled,
        String environment,
        String webhookUrl,
        String webhookFormat,
        String webhookToken,
        Duration repeat,
        Duration silence,
        Duration expectedWindow,
        Integer minExpected,
        Duration processingLag,
        Duration tailerStalled,
        Duration missesClearAfter,
        Integer diskPercent,
        String diskPath,
        Boolean backupExpected,
        Duration backupMaxAge,
        String tlsHost,
        String tlsConnect,
        Integer certificateDays
) {

    public AlertProperties {
        enabled = enabled == null || enabled;
        environment = blank(environment) ? "development" : environment.trim();
        webhookUrl = blank(webhookUrl) ? null : webhookUrl.trim();
        webhookFormat = blank(webhookFormat) ? "ntfy" : webhookFormat.trim().toLowerCase();
        webhookToken = blank(webhookToken) ? null : webhookToken.trim();
        repeat = repeat == null ? Duration.ofHours(6) : repeat;
        silence = silence == null ? Duration.ofMinutes(5) : silence;
        expectedWindow = expectedWindow == null ? Duration.ofMinutes(30) : expectedWindow;
        minExpected = minExpected == null ? 1 : Math.max(1, minExpected);
        processingLag = processingLag == null ? Duration.ofMinutes(10) : processingLag;
        tailerStalled = tailerStalled == null ? Duration.ofMinutes(5) : tailerStalled;
        missesClearAfter = missesClearAfter == null ? Duration.ofMinutes(30) : missesClearAfter;
        diskPercent = diskPercent == null ? 80 : diskPercent;
        diskPath = blank(diskPath) ? "/" : diskPath.trim();
        backupExpected = backupExpected != null && backupExpected;
        backupMaxAge = backupMaxAge == null ? Duration.ofHours(26) : backupMaxAge;
        tlsHost = blank(tlsHost) ? null : tlsHost.trim();
        tlsConnect = blank(tlsConnect) ? null : tlsConnect.trim();
        certificateDays = certificateDays == null ? 14 : certificateDays;
        if (!webhookFormat.equals("ntfy") && !webhookFormat.equals("json")) {
            throw new IllegalArgumentException("ift.alerts.webhook-format must be ntfy or json");
        }
    }

    /** The defaults, for code that is built without Spring. */
    public static AlertProperties defaults() {
        return new AlertProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null);
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }
}
