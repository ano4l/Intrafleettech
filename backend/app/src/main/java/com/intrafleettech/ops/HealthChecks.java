package com.intrafleettech.ops;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Measures the platform's own health (progress.md P6-4): are records arriving, is anything falling behind, is the
 * disk filling, did the backup run, is the certificate good. Reads only; {@link AlertRules} judges the result.
 *
 * <p>The same figures are published as metrics ({@code ift.ops.*}) for anyone who later adds a metrics server.
 */
@Service
public class HealthChecks {

    private static final Logger log = LoggerFactory.getLogger(HealthChecks.class);
    private static final long SAMPLE_EVERY_NANOS = 10_000_000_000L;
    private static final long RATE_WINDOW_NANOS = 300_000_000_000L;

    private record Sample(long nanos, double count) {
    }

    private final SystemDb db;
    private final MeterRegistry meters;
    private final AlertProperties settings;
    private final CertificateCheck certificates;
    private final boolean tailerEnabled;
    private final boolean processingEnabled;

    private final Deque<Sample> stored = new ArrayDeque<>();
    private double missesSeen;
    private Long lastMissNanos;
    private final AtomicReference<HealthSnapshot> latest = new AtomicReference<>();

    public HealthChecks(SystemDb db, MeterRegistry meters, AlertProperties settings, CertificateCheck certificates,
                        IftProperties properties) {
        this.db = db;
        this.meters = meters;
        this.settings = settings;
        this.certificates = certificates;
        this.tailerEnabled = properties.ingest() != null && properties.ingest().tailer() != null
                && properties.ingest().tailer().enabled();
        this.processingEnabled = properties.processing() == null || properties.processing().enabled();
        gauge("ift.ops.trackers.active", s -> s.activeTrackers());
        gauge("ift.ops.trackers.reporting", s -> s.reportingTrackers());
        gauge("ift.ops.trackers.expected", s -> s.expectedTrackers());
        gauge("ift.ops.seconds_since_record", HealthSnapshot::secondsSinceRecord);
        gauge("ift.ops.records_per_minute", HealthSnapshot::recordsPerMinute);
        gauge("ift.ops.processing.lag_seconds", HealthSnapshot::processingLagSeconds);
        gauge("ift.ops.refused_records", HealthSnapshot::refusedRecords);
        gauge("ift.ops.disk.used_percent", HealthSnapshot::diskUsedPercent);
    }

    private void gauge(String name, Function<HealthSnapshot, Number> value) {
        Gauge.builder(name, latest, ref -> {
            HealthSnapshot s = ref.get();
            Number n = s == null ? null : value.apply(s);
            return n == null ? Double.NaN : n.doubleValue();
        }).register(meters);
    }

    public synchronized HealthSnapshot snapshot() {
        record Trackers(int active, int reporting, int expected, Long since) {
        }
        Trackers trackers = db.jdbc().sql("""
                        SELECT count(*) FILTER (WHERE d.status = 'ACTIVE') AS active,
                               count(*) FILTER (WHERE d.status = 'ACTIVE'
                                                  AND d.last_received_at > now() - make_interval(secs => :silence)) AS reporting,
                               count(*) FILTER (WHERE d.status = 'ACTIVE' AND l.offline_since IS NULL
                                                  AND d.last_received_at > now() - make_interval(secs => :window)
                                                  AND (l.ignition OR l.movement)) AS expected,
                               floor(EXTRACT(EPOCH FROM now() - max(d.last_received_at)))::bigint AS since
                        FROM device d LEFT JOIN device_latest l ON l.device_id = d.id""")
                .param("silence", settings.silence().toSeconds())
                .param("window", settings.expectedWindow().toSeconds())
                .query((rs, row) -> new Trackers(rs.getInt("active"), rs.getInt("reporting"), rs.getInt("expected"),
                        (Long) rs.getObject("since")))
                .single();

        Integer behind = null;
        Long lag = null;
        if (processingEnabled) {
            record Behind(int trackers, long lag) {
            }
            // The first record each tracker still has waiting, found through the (device_id, ingest_seq) index.
            Behind b = db.jdbc().sql("""
                            SELECT count(*) AS trackers,
                                   COALESCE(floor(max(EXTRACT(EPOCH FROM now() - f.inserted_at))), 0)::bigint AS lag
                            FROM device d LEFT JOIN device_state s ON s.device_id = d.id
                            CROSS JOIN LATERAL (SELECT p.inserted_at FROM position p
                                                WHERE p.device_id = d.id AND p.ingest_seq > COALESCE(s.last_processed_seq, 0)
                                                ORDER BY p.ingest_seq LIMIT 1) f
                            WHERE d.last_seen IS NOT NULL""")
                    .query((rs, row) -> new Behind(rs.getInt("trackers"), rs.getLong("lag"))).single();
            behind = b.trackers();
            lag = b.lag();
        }

        long refused = db.jdbc().sql("SELECT count(*) FROM position_quarantine").query(Long.class).single();
        Long databaseBytes = db.jdbc().sql("SELECT pg_database_size(current_database())").query(Long.class).single();

        HealthSnapshot.Backup backup = db.jdbc().sql("""
                        SELECT (SELECT max(finished_at) FROM backup_run WHERE ok) AS last_success,
                               r.finished_at, r.ok, r.bytes, r.detail
                        FROM (SELECT 1) one
                        LEFT JOIN LATERAL (SELECT * FROM backup_run ORDER BY finished_at DESC, id DESC LIMIT 1) r ON true""")
                .query((rs, row) -> new HealthSnapshot.Backup(instant(rs.getTimestamp("finished_at")),
                        (Boolean) rs.getObject("ok"), instant(rs.getTimestamp("last_success")),
                        (Long) rs.getObject("bytes"), rs.getString("detail")))
                .single();

        double misses = count("ift.ingest.tailer.recovered");
        long now = System.nanoTime();
        if (misses > missesSeen) {
            lastMissNanos = now;
        }
        missesSeen = misses;

        HealthSnapshot snapshot = new HealthSnapshot(Instant.now(), trackers.active(), trackers.reporting(),
                trackers.expected(), trackers.since(), perMinute(count("ift.ingest.inserted"), now), (long) misses,
                lastMissNanos == null ? null : (now - lastMissNanos) / 1_000_000_000L,
                tailerEnabled ? value("ift.ingest.tailer.seconds_since_success") : null,
                tailerEnabled ? schemaOk() : null,
                behind, lag, refused, diskUsedPercent(), databaseBytes, backup,
                settings.tlsHost() == null ? null : certificate());
        latest.set(snapshot);
        return snapshot;
    }

    private HealthSnapshot.Certificate certificate() {
        try {
            return certificates.cached(settings.tlsHost(), settings.tlsConnect());
        } catch (RuntimeException e) {
            log.warn("Certificate check failed: {}", e.toString());
            return null;
        }
    }

    /** Stored records a minute, over at most the last five minutes. Calling this often does no harm. */
    private double perMinute(double total, long now) {
        if (stored.isEmpty() || now - stored.peekLast().nanos() >= SAMPLE_EVERY_NANOS) {
            stored.addLast(new Sample(now, total));
        }
        while (stored.size() > 2 && now - stored.peekFirst().nanos() > RATE_WINDOW_NANOS) {
            stored.removeFirst();
        }
        Sample first = stored.peekFirst();
        double minutes = (now - first.nanos()) / 60e9;
        return minutes < 0.15 ? 0 : Math.max(0, (total - first.count()) / minutes);
    }

    private double count(String name) {
        double total = 0;
        for (Counter counter : meters.find(name).counters()) {
            total += counter.count();
        }
        return total;
    }

    private Long value(String name) {
        Gauge gauge = meters.find(name).gauge();
        return gauge == null || Double.isNaN(gauge.value()) ? null : (long) gauge.value();
    }

    /** The tailer's own verdict on the gateway's tables: -1 not checked yet, 0 changed, 1 as expected. */
    private Boolean schemaOk() {
        Long state = value("ift.ingest.tailer.schema_ok");
        return state == null || state < 0 ? null : state == 1;
    }

    private Integer diskUsedPercent() {
        File path = new File(settings.diskPath());
        long total = path.getTotalSpace();
        return total <= 0 ? null : (int) Math.round(100.0 * (total - path.getUsableSpace()) / total);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
