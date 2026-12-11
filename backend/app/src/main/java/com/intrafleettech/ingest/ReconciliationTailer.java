package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.DataSourceConfig.TraccarDb;
import com.intrafleettech.config.IftProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Feeder B (progress.md P2-7): reads Traccar's own position table and sends anything Feeder A lost (app down
 * longer than Traccar's retries, a crash between Traccar saving and forwarding) through the same idempotent sink.
 * Rows already stored are simply duplicates.
 *
 * <p>Reads rows in id order and stops at the first one younger than {@code lag}, so Feeder A normally delivers first
 * and the cursor never passes a row that has not been read. It re-reads {@code overlap} ids behind its cursor because
 * Traccar's ids are not committed strictly in order; rows it has already handled there are skipped from memory.
 *
 * <p>Before reading, it checks that Traccar's tables still have the columns and types it reads (a Traccar upgrade
 * could rename one). On a mismatch it logs an error, sets the gauge {@code ift.ingest.tailer.schema_ok} to 0 and
 * refuses to run, rather than quarantining every row as malformed.
 */
@Component
@ConditionalOnProperty(prefix = "ift.ingest.tailer", name = "enabled", havingValue = "true")
public class ReconciliationTailer {

    public static final String CURSOR = "traccar_positions";

    private static final Logger log = LoggerFactory.getLogger(ReconciliationTailer.class);

    private final TraccarDb traccar;
    private final SystemDb db;
    private final TelemetrySink sink;
    private final com.intrafleettech.commands.CommandService commands;
    private final ObjectMapper json;
    private final IftProperties.Tailer settings;
    private final Clock clock;
    private final MeterRegistry meters;
    private final ReentrantLock running = new ReentrantLock();
    private final AtomicInteger schemaOk = new AtomicInteger(-1); // -1 not checked yet, 0 mismatch, 1 fine
    private final AtomicLong lastSuccess;
    /** Ids inside the overlap that have already been through the sink, so re-reading them costs one query, no writes. */
    private final TreeSet<Long> processed = new TreeSet<>();

    /** How far Traccar's clock may be ahead of ours before its timestamps are taken to be in another time zone. */
    private static final Duration CLOCK_TOLERANCE = Duration.ofMinutes(10);

    /** Traccar columns the tailer reads, with the data types it can handle (information_schema names). */
    static final Map<String, Map<String, Set<String>>> EXPECTED_COLUMNS = Map.of(
            "tc_positions", Map.ofEntries(
                    Map.entry("id", Set.of("integer", "bigint")),
                    Map.entry("deviceid", Set.of("integer", "bigint")),
                    Map.entry("devicetime", Set.of("timestamp without time zone")),
                    Map.entry("servertime", Set.of("timestamp without time zone")),
                    Map.entry("valid", Set.of("boolean")),
                    Map.entry("latitude", Set.of("double precision")),
                    Map.entry("longitude", Set.of("double precision")),
                    Map.entry("altitude", Set.of("double precision")),
                    Map.entry("speed", Set.of("double precision")),
                    Map.entry("course", Set.of("double precision")),
                    Map.entry("attributes", Set.of("character varying", "text"))),
            "tc_devices", Map.of(
                    "id", Set.of("integer", "bigint"),
                    "uniqueid", Set.of("character varying", "text")));

    public ReconciliationTailer(TraccarDb traccar, SystemDb db, TelemetrySink sink,
                                com.intrafleettech.commands.CommandService commands, ObjectMapper json,
                                IftProperties properties, Clock clock, MeterRegistry meters) {
        this.commands = commands;
        this.traccar = traccar;
        this.db = db;
        this.sink = sink;
        this.json = json;
        this.settings = properties.ingest().tailer();
        this.clock = clock;
        this.meters = meters;
        this.lastSuccess = new AtomicLong(clock.millis());
        meters.gauge("ift.ingest.tailer.schema_ok", schemaOk);
        // Alert when this grows well beyond the run interval: the tailer is stuck or failing.
        meters.gauge("ift.ingest.tailer.seconds_since_success", lastSuccess, last -> (clock.millis() - last.get()) / 1000.0);
    }

    /** Problems with Traccar's schema for this tailer; empty when everything it reads is present. */
    public static List<String> schemaProblems(JdbcClient jdbc) {
        List<String> problems = new ArrayList<>();
        EXPECTED_COLUMNS.forEach((table, columns) -> {
            Map<String, String> actual = new java.util.HashMap<>();
            jdbc.sql("""
                            SELECT column_name, data_type FROM information_schema.columns
                            WHERE table_schema = current_schema() AND table_name = :t""")
                    .param("t", table)
                    .query((rs, n) -> actual.put(rs.getString(1), rs.getString(2)))
                    .list();
            if (actual.isEmpty()) {
                problems.add(table + " is missing");
                return;
            }
            columns.forEach((column, types) -> {
                String type = actual.get(column);
                if (type == null) {
                    problems.add(table + "." + column + " is missing");
                } else if (!types.contains(type)) {
                    problems.add(table + "." + column + " is " + type + ", expected one of " + types);
                }
            });
        });
        problems.sort(null);
        return problems;
    }

    /** Checks Traccar's schema once at start-up, so a mismatch shows in the log straight away. */
    @EventListener(ApplicationReadyEvent.class)
    public void checkSchemaAtStartup() {
        try {
            verifySchema();
        } catch (RuntimeException e) {
            log.error("Reconciliation tailer cannot start: {}", e.getMessage());
        }
    }

    private void verifySchema() {
        if (schemaOk.get() == 1) {
            return;
        }
        List<String> problems = schemaProblems(traccar.jdbc());
        if (!problems.isEmpty()) {
            schemaOk.set(0);
            throw new IllegalStateException("Traccar's schema is not what the tailer reads (" + String.join("; ", problems)
                    + "). Check the Traccar version against progress.md before re-enabling.");
        }
        schemaOk.set(1);
    }

    private record Row(long id, String imei, LocalDateTime deviceTime, LocalDateTime serverTime, boolean valid,
                       double latitude, double longitude, double altitude, double speed, double course,
                       String attributes) {
    }

    public record RunSummary(int rowsRead, int recovered, long cursor) {
    }

    private record Reply(String imei, String text, Instant at) {
    }

    @Scheduled(fixedDelayString = "${ift.ingest.tailer.interval:30s}", initialDelayString = "${ift.ingest.tailer.initial-delay:PT30S}")
    public void scheduled() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.error("Reconciliation run failed; will retry: {}", e.getMessage());
        }
    }

    public RunSummary runOnce() {
        if (!running.tryLock()) {
            return new RunSummary(0, 0, currentCursor());
        }
        try {
            verifySchema();
            long cursor = restartIfTraccarStartedAgain(currentCursor());
            long from = Math.max(0, cursor - settings.overlap());
            processed.headSet(from, true).clear();
            // Traccar writes timestamps without zone, in its JVM zone, which must be UTC (checked below).
            Instant now = clock.instant();
            LocalDateTime cutoff = LocalDateTime.ofInstant(now.minus(settings.lag()), ZoneOffset.UTC);
            LocalDateTime impossible = LocalDateTime.ofInstant(now.plus(CLOCK_TOLERANCE), ZoneOffset.UTC);
            int read = 0;
            int recovered = 0;
            boolean more = true;
            while (more) {
                List<Row> rows = traccar.jdbc().sql("""
                                SELECT p.id, d.uniqueid AS imei, p.devicetime AS device_time, p.servertime AS server_time,
                                       p.valid, p.latitude, p.longitude, p.altitude, p.speed, p.course, p.attributes
                                FROM tc_positions p JOIN tc_devices d ON d.id = p.deviceid
                                WHERE p.id > :afterId
                                ORDER BY p.id LIMIT :maxRows""")
                        .param("afterId", from).param("maxRows", settings.batchSize())
                        .query(Row.class).list();
                more = rows.size() == settings.batchSize();
                // Rows are taken strictly in id order, up to the first one that is not old enough yet. Stopping there
                // (instead of skipping it and going on) is what keeps the cursor from ever passing an unread row:
                // Traccar stamps the server time when a packet is decoded but gives out ids when each record is
                // stored, so under load a young row can have a much lower id than an old one.
                List<Row> due = new ArrayList<>(rows.size());
                for (Row row : rows) {
                    if (row.serverTime().isAfter(impossible)) {
                        schemaOk.set(0);
                        throw new IllegalStateException("Traccar position " + row.id() + " has server time " + row.serverTime()
                                + ", which is in the future in UTC. Traccar must run with its time zone set to UTC "
                                + "(TZ=UTC); otherwise every record would be stored twice, hours apart.");
                    }
                    if (!row.serverTime().isBefore(cutoff)) {
                        more = false;
                        break;
                    }
                    due.add(row);
                }
                if (due.isEmpty()) {
                    break;
                }
                List<TelemetryRecord> records = new ArrayList<>(due.size());
                List<Reply> replies = new ArrayList<>();
                for (Row row : due) {
                    if (processed.contains(row.id())) {
                        continue; // read again only because it lies in the overlap
                    }
                    try {
                        JsonNode position = toPositionJson(row);
                        java.util.Optional<String> reply = TraccarPositionAdapter.commandReply(position);
                        if (reply.isPresent()) {
                            // A tracker's answer to a command, not a position; a no-op if the forwarder delivered it.
                            replies.add(new Reply(row.imei(), reply.get(), row.serverTime().toInstant(ZoneOffset.UTC)));
                            continue;
                        }
                        records.add(TraccarPositionAdapter.toRecord(row.imei(), position,
                                TelemetryRecord.Source.TRACCAR_TAILER));
                    } catch (RuntimeException e) {
                        sink.quarantineMalformed(TelemetryRecord.Source.TRACCAR_TAILER.name(), row.imei(),
                                json.valueToTree(row), "MALFORMED");
                    }
                }
                if (!records.isEmpty()) {
                    recovered += sink.ingest(records, null, null, null).inserted();
                }
                // Outside the try above: a database failure must fail the run, not quarantine the reply.
                replies.forEach(reply -> commands.recordReply(reply.imei(), reply.text(), reply.at()));
                due.forEach(row -> processed.add(row.id()));
                read += due.size();
                from = due.getLast().id();
                if (from > cursor) {
                    // Saved page by page: a failure later in the run does not undo what is already stored.
                    cursor = from;
                    saveCursor(cursor);
                    processed.headSet(cursor - settings.overlap(), true).clear();
                }
            }
            lastSuccess.set(clock.millis());
            if (recovered > 0) {
                meters.counter("ift.ingest.tailer.recovered").increment(recovered);
                log.warn("Reconciliation recovered {} records that the forwarder did not deliver", recovered);
            }
            return new RunSummary(read, recovered, cursor);
        } finally {
            running.unlock();
        }
    }

    /**
     * Traccar's ids only grow. If its newest id is far below the cursor, its database was restored from an older
     * backup or created afresh, and new rows would get ids the cursor has already passed: start again from the
     * beginning (everything already stored is a duplicate and costs little).
     */
    private long restartIfTraccarStartedAgain(long cursor) {
        Long newest = traccar.jdbc().sql("SELECT max(id) FROM tc_positions").query(Long.class).optional().orElse(null);
        if (newest == null || newest >= cursor - settings.overlap()) {
            return cursor;
        }
        log.error("Traccar's newest position id ({}) is far below the reconciliation cursor ({}): its database was "
                + "restored or recreated. Reading it again from the beginning.", newest, cursor);
        meters.counter("ift.ingest.tailer.restarts").increment();
        db.jdbc().sql("UPDATE ingest_cursor SET value = 0, updated_at = now() WHERE name = :n").param("n", CURSOR).update();
        processed.clear();
        return 0;
    }

    private JsonNode toPositionJson(Row row) {
        ObjectNode position = json.createObjectNode();
        position.put("id", row.id());
        position.put("deviceTime", row.deviceTime().atOffset(ZoneOffset.UTC).toString());
        position.put("serverTime", row.serverTime().atOffset(ZoneOffset.UTC).toString());
        position.put("valid", row.valid());
        position.put("latitude", row.latitude());
        position.put("longitude", row.longitude());
        position.put("altitude", row.altitude());
        position.put("speed", row.speed());
        position.put("course", row.course());
        try {
            position.set("attributes", row.attributes() == null ? json.createObjectNode() : json.readTree(row.attributes()));
        } catch (Exception e) {
            throw new IllegalArgumentException("unreadable attributes", e);
        }
        return position;
    }

    private long currentCursor() {
        return db.jdbc().sql("SELECT value FROM ingest_cursor WHERE name = :n").param("n", CURSOR)
                .query(Long.class).optional().orElse(0L);
    }

    private void saveCursor(long value) {
        db.jdbc().sql("""
                        INSERT INTO ingest_cursor (name, value) VALUES (:n, :v)
                        ON CONFLICT (name) DO UPDATE SET value = GREATEST(ingest_cursor.value, EXCLUDED.value), updated_at = now()""")
                .param("n", CURSOR).param("v", value).update();
    }
}
