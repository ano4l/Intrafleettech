package com.intrafleettech.ops;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Turns health measurements into alerts that are reported once when they start, again every few hours while they
 * last, and once when they end (progress.md P6-4).
 *
 * <p>The state is kept in the database, so a restart neither repeats a report nor forgets one that is owed: a
 * message the channel did not accept is tried again on the next evaluation.
 */
@Service
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);
    /** An "it is over" message that could not be delivered is given up after this long. */
    private static final Duration RESOLVED_RETRY = Duration.ofHours(24);
    private static final Duration FRESH = Duration.ofSeconds(90);

    /** One alert as staff see it. */
    public record Alert(String key, boolean firing, Instant since, String title, String detail, Instant notifiedAt) {
    }

    public record Status(String environment, boolean channelConfigured, HealthSnapshot health, List<Alert> alerts) {
    }

    private final HealthChecks checks;
    private final AlertNotifier notifier;
    private final AlertProperties settings;
    private final SystemDb db;
    private volatile Status last;

    public AlertService(HealthChecks checks, AlertNotifier notifier, AlertProperties settings, SystemDb db) {
        this.checks = checks;
        this.notifier = notifier;
        this.settings = settings;
        this.db = db;
    }

    /** The latest evaluation, made now if there is none or it is old (the background job is off, or just started). */
    public Status status() {
        Status s = last;
        if (s != null && Duration.between(s.health().at(), Instant.now()).compareTo(FRESH) < 0) {
            return s;
        }
        return evaluate();
    }

    /** Measures, judges, records what changed and reports it. */
    public synchronized Status evaluate() {
        HealthSnapshot health = checks.snapshot();
        Map<String, Alert> known = load();
        Set<String> firing = known.values().stream().filter(Alert::firing).map(Alert::key).collect(Collectors.toSet());
        Instant now = health.at();

        for (AlertRules.Finding finding : AlertRules.evaluate(health, settings, firing)) {
            Alert before = known.get(finding.key());
            if (finding.firing()) {
                if (before == null || !before.firing()) {
                    save(finding, true, true);
                    report(finding);
                } else {
                    save(finding, true, false);
                    boolean due = before.notifiedAt() == null
                            || Duration.between(before.notifiedAt(), now).compareTo(settings.repeat()) >= 0;
                    if (due) {
                        report(finding);
                    }
                }
            } else if (before != null && before.firing()) {
                save(finding, false, true);
                report(finding);
            } else if (before != null && before.notifiedAt() == null
                    && Duration.between(before.since(), now).compareTo(RESOLVED_RETRY) < 0) {
                report(finding); // the end of an alert that could not be reported earlier
            }
        }
        Status status = new Status(settings.environment(), notifier.configured(), health, List.copyOf(load().values()));
        last = status;
        return status;
    }

    /** Sends a message that is plainly a test, so the channel can be checked when it is set up. */
    public boolean sendTest() {
        return notifier.send(true, "Test message", "This is a test of the alert channel, sent by staff. Nothing is wrong.");
    }

    private void report(AlertRules.Finding finding) {
        if (notifier.send(finding.firing(), finding.title(), finding.detail())) {
            db.jdbc().sql("UPDATE ops_alert SET notified_at = now() WHERE key = :k").param("k", finding.key()).update();
        }
    }

    private void save(AlertRules.Finding finding, boolean firing, boolean changed) {
        if (changed) {
            log.warn("Alert {} {}: {}", finding.key(), firing ? "started" : "ended", finding.detail());
            db.jdbc().sql("""
                            INSERT INTO ops_alert (key, firing, since, title, detail, notified_at)
                            VALUES (:k, :f, now(), :t, :d, NULL)
                            ON CONFLICT (key) DO UPDATE SET firing = EXCLUDED.firing, since = now(),
                                title = EXCLUDED.title, detail = EXCLUDED.detail, notified_at = NULL, updated_at = now()""")
                    .param("k", finding.key()).param("f", firing).param("t", finding.title())
                    .param("d", finding.detail()).update();
        } else {
            db.jdbc().sql("UPDATE ops_alert SET detail = :d, updated_at = now() WHERE key = :k")
                    .param("k", finding.key()).param("d", finding.detail()).update();
        }
    }

    private Map<String, Alert> load() {
        Map<String, Alert> alerts = new java.util.LinkedHashMap<>();
        db.jdbc().sql("SELECT key, firing, since, title, detail, notified_at FROM ops_alert ORDER BY firing DESC, since DESC")
                .query((rs, row) -> new Alert(rs.getString("key"), rs.getBoolean("firing"),
                        rs.getTimestamp("since").toInstant(), rs.getString("title"), rs.getString("detail"),
                        instant(rs.getTimestamp("notified_at"))))
                .list().forEach(alert -> alerts.put(alert.key(), alert));
        return alerts;
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
