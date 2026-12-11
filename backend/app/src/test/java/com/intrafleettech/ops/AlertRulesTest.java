package com.intrafleettech.ops;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Each alert rule, judged from a hand-built measurement (P6-4). */
class AlertRulesTest {

    private static final Instant NOW = Instant.parse("2026-12-11T08:00:00Z");
    private static final AlertProperties DEFAULTS = AlertProperties.defaults();

    /** A healthy platform; each test changes one thing. */
    private static HealthSnapshot healthy() {
        return new HealthSnapshot(NOW, 10, 6, 4, 20L, 12.0, 0, null, 15L, true, 0, 0L, 0, 40, 500L << 20,
                new HealthSnapshot.Backup(NOW.minus(5, ChronoUnit.HOURS), true, NOW.minus(5, ChronoUnit.HOURS), 1L << 20, "ok"),
                new HealthSnapshot.Certificate("app.example.test", 60L, true, null));
    }

    private static HealthSnapshot with(Long sinceRecord, int expected) {
        HealthSnapshot h = healthy();
        return new HealthSnapshot(h.at(), h.activeTrackers(), 0, expected, sinceRecord, 0, h.forwarderMisses(),
                h.secondsSinceForwarderMiss(), h.tailerSecondsSinceRun(), h.tailerSchemaOk(), h.trackersBehind(),
                h.processingLagSeconds(), h.refusedRecords(), h.diskUsedPercent(), h.databaseBytes(), h.backup(),
                h.certificate());
    }

    private static AlertProperties settings(boolean backupExpected, String tlsHost) {
        return new AlertProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                backupExpected, null, tlsHost, null, null);
    }

    private static AlertRules.Finding finding(List<AlertRules.Finding> all, String key) {
        return all.stream().filter(f -> f.key().equals(key)).findFirst().orElse(null);
    }

    private static boolean fires(HealthSnapshot s, AlertProperties p, String key, String... firingBefore) {
        AlertRules.Finding f = finding(AlertRules.evaluate(s, p, Set.of(firingBefore)), key);
        assertThat(f).as("a verdict on " + key).isNotNull();
        return f.firing();
    }

    @Test
    void aHealthyPlatformRaisesNothing() {
        assertThat(AlertRules.evaluate(healthy(), settings(true, "app.example.test"), Set.of()))
                .hasSize(7).noneMatch(AlertRules.Finding::firing);
    }

    @Test
    void silenceIsAnOutageOnlyWhileTrackersWereExpected() {
        // Five minutes without a record while four trucks were driving.
        assertThat(fires(with(300L, 4), DEFAULTS, AlertRules.NO_RECORDS)).isTrue();
        assertThat(fires(with(299L, 4), DEFAULTS, AlertRules.NO_RECORDS)).isFalse();
        // The whole fleet is parked overnight: hours of silence are normal.
        assertThat(fires(with(7200L, 0), DEFAULTS, AlertRules.NO_RECORDS)).isFalse();
        // No tracker has ever reported (a new installation).
        assertThat(fires(with(null, 0), DEFAULTS, AlertRules.NO_RECORDS)).isFalse();
    }

    @Test
    void anOutageLastsUntilARecordArrives() {
        // After half an hour the trackers are no longer "expected", but nothing has arrived: still an outage.
        assertThat(fires(with(3600L, 0), DEFAULTS, AlertRules.NO_RECORDS, AlertRules.NO_RECORDS)).isTrue();
        assertThat(fires(with(10L, 0), DEFAULTS, AlertRules.NO_RECORDS, AlertRules.NO_RECORDS)).isFalse();
    }

    @Test
    void theNumberOfTrackersItTakesCanBeRaised() {
        AlertProperties two = new AlertProperties(null, null, null, null, null, null, null, null, 2, null, null, null,
                null, null, null, null, null, null, null);
        assertThat(fires(with(600L, 1), two, AlertRules.NO_RECORDS)).isFalse();
        assertThat(fires(with(600L, 2), two, AlertRules.NO_RECORDS)).isTrue();
    }

    @Test
    void aRecoveredRecordAlertsAndThenClears() {
        HealthSnapshot h = healthy();
        HealthSnapshot recent = new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 7, 60L, 15L, true, 0, 0L, 0, 40,
                h.databaseBytes(), h.backup(), h.certificate());
        HealthSnapshot old = new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 7, 1800L, 15L, true, 0, 0L, 0, 40,
                h.databaseBytes(), h.backup(), h.certificate());
        assertThat(fires(recent, DEFAULTS, AlertRules.FORWARDER_MISSES)).isTrue();
        assertThat(finding(AlertRules.evaluate(recent, DEFAULTS, Set.of()), AlertRules.FORWARDER_MISSES).detail())
                .contains("7 since");
        assertThat(fires(old, DEFAULTS, AlertRules.FORWARDER_MISSES, AlertRules.FORWARDER_MISSES)).isFalse();
    }

    @Test
    void reconciliationProcessingAndDisk() {
        HealthSnapshot h = healthy();
        HealthSnapshot stalled = new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 0, null, 300L, true, 3, 600L, 0, 80,
                h.databaseBytes(), h.backup(), h.certificate());
        assertThat(fires(stalled, DEFAULTS, AlertRules.RECONCILIATION)).isTrue();
        assertThat(fires(stalled, DEFAULTS, AlertRules.PROCESSING)).isTrue();
        assertThat(fires(stalled, DEFAULTS, AlertRules.DISK)).isTrue();

        HealthSnapshot schema = new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 0, null, 5L, false, 0, 599L, 0, 79,
                h.databaseBytes(), h.backup(), h.certificate());
        assertThat(fires(schema, DEFAULTS, AlertRules.RECONCILIATION)).isTrue();
        assertThat(fires(schema, DEFAULTS, AlertRules.PROCESSING)).isFalse();
        assertThat(fires(schema, DEFAULTS, AlertRules.DISK)).isFalse();

        // Jobs that are switched off, and a disk that could not be read: no alert, and a stuck one is released.
        HealthSnapshot off = new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 0, null, null, null, null, null, 0, null,
                null, h.backup(), h.certificate());
        assertThat(fires(off, DEFAULTS, AlertRules.RECONCILIATION, AlertRules.RECONCILIATION)).isFalse();
        assertThat(fires(off, DEFAULTS, AlertRules.PROCESSING, AlertRules.PROCESSING)).isFalse();
        assertThat(finding(AlertRules.evaluate(off, DEFAULTS, Set.of()), AlertRules.DISK)).isNull();
    }

    private static HealthSnapshot backup(HealthSnapshot.Backup backup) {
        HealthSnapshot h = healthy();
        return new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 0, null, 15L, true, 0, 0L, 0, 40, h.databaseBytes(),
                backup, h.certificate());
    }

    @Test
    void theBackupMustHaveSucceededWithinTheLastDay() {
        AlertProperties expected = settings(true, null);
        Instant yesterday = NOW.minus(27, ChronoUnit.HOURS);
        assertThat(fires(backup(HealthSnapshot.Backup.NONE), expected, AlertRules.BACKUP)).isTrue();
        assertThat(fires(backup(new HealthSnapshot.Backup(yesterday, true, yesterday, 1L, "ok")), expected, AlertRules.BACKUP))
                .as("the nightly run did not happen").isTrue();
        assertThat(fires(backup(new HealthSnapshot.Backup(NOW, false, yesterday, null, "upload refused")), expected,
                AlertRules.BACKUP)).isTrue();
        assertThat(finding(AlertRules.evaluate(backup(new HealthSnapshot.Backup(NOW, false, null, null, "upload refused")),
                expected, Set.of()), AlertRules.BACKUP).detail()).contains("upload refused");
        assertThat(fires(healthy(), expected, AlertRules.BACKUP)).isFalse();
        // Where no backup is expected (development), its absence is not an alert.
        assertThat(fires(backup(HealthSnapshot.Backup.NONE), DEFAULTS, AlertRules.BACKUP, AlertRules.BACKUP)).isFalse();
    }

    private static HealthSnapshot certificate(HealthSnapshot.Certificate certificate) {
        HealthSnapshot h = healthy();
        return new HealthSnapshot(h.at(), 10, 6, 4, 20L, 12.0, 0, null, 15L, true, 0, 0L, 0, 40, h.databaseBytes(),
                h.backup(), certificate);
    }

    @Test
    void theCertificateMustBeTrustedAndNotAboutToExpire() {
        AlertProperties watched = settings(false, "app.example.test");
        assertThat(fires(certificate(new HealthSnapshot.Certificate("app.example.test", 13L, true, null)), watched,
                AlertRules.CERTIFICATE)).isTrue();
        assertThat(fires(certificate(new HealthSnapshot.Certificate("app.example.test", 14L, true, null)), watched,
                AlertRules.CERTIFICATE)).isFalse();
        assertThat(fires(certificate(new HealthSnapshot.Certificate("app.example.test", 80L, false, "unknown issuer")),
                watched, AlertRules.CERTIFICATE)).isTrue();
        // It could not be read at all: no verdict, so the alert keeps whatever state it had.
        assertThat(finding(AlertRules.evaluate(certificate(new HealthSnapshot.Certificate("app.example.test", null, null,
                "connection refused")), watched, Set.of()), AlertRules.CERTIFICATE)).isNull();
        assertThat(fires(healthy(), DEFAULTS, AlertRules.CERTIFICATE, AlertRules.CERTIFICATE)).isFalse();
    }

    @Test
    void durationsReadAsAPersonSaysThem() {
        assertThat(AlertRules.span(45)).isEqualTo("45 seconds");
        assertThat(AlertRules.span(420)).isEqualTo("7 minutes");
        assertThat(AlertRules.span(3 * 3600)).isEqualTo("3 hours");
        assertThat(AlertRules.span(3 * 86400)).isEqualTo("3 days");
    }
}
