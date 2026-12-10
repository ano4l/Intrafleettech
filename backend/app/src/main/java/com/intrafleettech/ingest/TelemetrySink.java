package com.intrafleettech.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The single, idempotent destination for telemetry from every feeder (progress.md P2-5, section 3.3).
 *
 * <p>Per call, in one transaction on the system role:
 * <ol>
 *   <li>lock the row of every tracker in the call, in device-ID order;</li>
 *   <li>read those trackers' assignments and live rows;</li>
 *   <li>insert all positions in one statement, each stamped with the tenant and vehicle of the assignment valid at
 *       its device time, {@code ON CONFLICT DO NOTHING} on (device, device time, event);</li>
 *   <li>refresh {@code device.last_seen}, the live position and the readings-seen list in one statement.</li>
 * </ol>
 * Records that cannot be stored go to quarantine. Listeners are told only after the commit.
 *
 * <p>Why the tracker's row is locked first:
 * <ul>
 *   <li>Reassigning a tracker takes the same lock, so a record can never be stamped with a client that the tracker
 *       has just been moved away from, and the live rows can never be rebuilt for the old client.</li>
 *   <li>Everything else a call touches belongs to one tracker, so two calls can never wait on each other in a
 *       circle (no deadlocks between the forwarder, the tailer and staff actions).</li>
 *   <li>For one tracker, {@code ingest_seq} order is commit order: a reader that remembers the last sequence it
 *       processed per tracker never misses a row.</li>
 * </ul>
 * The cost of a call is a fixed handful of statements whether it carries one record or a thousand.
 */
@Service
public class TelemetrySink {

    /** Records dated before this are tracker clock faults (no GNSS time yet). */
    public static final Instant EARLIEST_VALID = Instant.parse("2020-01-01T00:00:00Z");
    /**
     * Records dated further ahead than this are clock faults too. It is kept short because a future record would
     * hold the live position, which only moves forward, until real time caught up with it.
     */
    public static final Duration FUTURE_TOLERANCE = Duration.ofMinutes(10);
    /** A tracker sends a few dozen readings; more than this in one record is a fault or an attack. */
    public static final int MAX_READINGS = 200;

    public enum Outcome { INSERTED, DUPLICATE, QUARANTINED }

    public record Result(int inserted, int duplicates, int quarantined, List<Ingested> ingested) {
    }

    /** A newly stored record, for listeners (trips, alerts and live updates in later phases). */
    public record Ingested(long ingestSeq, long tenantId, long deviceId, Long vehicleId, TelemetryRecord record) {
    }

    /** Published after commit, only when at least one record was inserted. */
    public record PositionsIngested(List<Ingested> positions) {
    }

    private static final Logger log = LoggerFactory.getLogger(TelemetrySink.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final Pattern IMEI = Pattern.compile("[0-9]{15}");
    private static final Instant SANE_FROM = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant SANE_TO = Instant.parse("2200-01-01T00:00:00Z");

    private final SystemDb db;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final MeterRegistry meters;

    public TelemetrySink(SystemDb db, ObjectMapper json, ApplicationEventPublisher events, Clock clock,
                         MeterRegistry meters) {
        this.db = db;
        this.json = json;
        this.events = events;
        this.clock = clock;
        this.meters = meters;
    }

    /** The outcome of one transaction. */
    private static final class Batch {
        final List<Ingested> ingested = new ArrayList<>();
        int duplicates;
        int quarantined;

        void add(Batch other) {
            ingested.addAll(other.ingested);
            duplicates += other.duplicates;
            quarantined += other.quarantined;
        }
    }

    /**
     * Stores the records and, when {@code rawPayload} is given, the gateway message as received. Throws if the
     * database fails, so the feeder retries; never throws for bad data (that is quarantined).
     */
    public Result ingest(List<TelemetryRecord> records, String rawImei, Object rawPayload, String rawSource) {
        List<TelemetryRecord> ordered = records.stream()
                .sorted(Comparator.comparing(TelemetryRecord::imei)
                        .thenComparing(TelemetryRecord::deviceTime)
                        .thenComparing(TelemetryRecord::eventIoId))
                .toList();
        String rawRef = records.isEmpty() ? null : records.getFirst().sourceRef();
        Batch batch;
        try {
            batch = transaction(ordered, rawSource, rawImei, rawRef, rawPayload);
        } catch (DataIntegrityViolationException refused) {
            // Something in the data is not storable (a value out of range for its column, text the database will not
            // take). Failing the call would make the feeder send the same data for ever, and for the tailer would
            // block everything behind it: store what can be stored and quarantine the rest.
            if (ordered.isEmpty()) {
                throw refused;
            }
            batch = oneByOne(ordered, rawSource, rawImei, rawRef, rawPayload);
        }
        for (TelemetryRecord.Source source : TelemetryRecord.Source.values()) {
            long n = records.stream().filter(r -> r.source() == source).count();
            if (n > 0) {
                meters.counter("ift.ingest.records", "source", source.name()).increment(n);
            }
        }
        meters.counter("ift.ingest.inserted").increment(batch.ingested.size());
        meters.counter("ift.ingest.duplicates").increment(batch.duplicates);
        meters.counter("ift.ingest.quarantined").increment(batch.quarantined);
        if (!batch.ingested.isEmpty()) {
            events.publishEvent(new PositionsIngested(List.copyOf(batch.ingested)));
        }
        return new Result(batch.ingested.size(), batch.duplicates, batch.quarantined, List.copyOf(batch.ingested));
    }

    /** Stores a payload that could not even be turned into records. */
    public void quarantineMalformed(String source, String imei, Object payload, String reason) {
        try {
            db.tx().executeWithoutResult(status -> quarantine(source, imei, reason, null, payload));
        } catch (DataIntegrityViolationException refused) {
            String cause = String.valueOf(refused.getMostSpecificCause().getMessage());
            db.tx().executeWithoutResult(status -> quarantine(source, imei, reason, null,
                    Map.of("error", "payload not storable: " + cause)));
        }
        meters.counter("ift.ingest.quarantined").increment();
    }

    /** One transaction, tried again a few times if it loses a lock race or waits too long for a lock. */
    private Batch transaction(List<TelemetryRecord> ordered, String rawSource, String rawImei, String rawRef, Object rawPayload) {
        for (int attempt = 1; ; attempt++) {
            try {
                return db.tx().execute(status -> {
                    if (rawPayload != null) {
                        db.jdbc().sql("INSERT INTO ingest_raw (source, imei, source_ref, payload) VALUES (:s, :imei, :ref, CAST(:p AS jsonb))")
                                .param("s", rawSource)
                                .param("imei", printable(rawImei))
                                .param("ref", rawRef)
                                .param("p", toJson(rawPayload))
                                .update();
                    }
                    return store(ordered);
                });
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                meters.counter("ift.ingest.lock.retries").increment();
            }
        }
    }

    private Batch oneByOne(List<TelemetryRecord> ordered, String rawSource, String rawImei, String rawRef, Object rawPayload) {
        Batch total = new Batch();
        boolean rawStored = false;
        for (TelemetryRecord record : ordered) {
            try {
                // The raw message goes with the first record that can be stored.
                total.add(transaction(List.of(record), rawSource, rawImei, rawRef, rawStored ? null : rawPayload));
                rawStored = true;
            } catch (DataIntegrityViolationException e) {
                String cause = String.valueOf(e.getMostSpecificCause().getMessage());
                log.warn("Quarantining a record of {} that the database refused: {}", printable(record.imei()), cause);
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("imei", printable(record.imei()));
                summary.put("deviceTime", record.deviceTime().toString());
                summary.put("eventIoId", record.eventIoId());
                summary.put("source", record.source().name());
                summary.put("sourceRef", printable(record.sourceRef()));
                summary.put("error", cause);
                db.tx().executeWithoutResult(status ->
                        quarantine(record.source().name(), record.imei(), "NOT_STORABLE", record.deviceTime(), summary));
                total.quarantined++;
            }
        }
        return total;
    }

    // ------------------------------------------------------------------------------------------------ one call

    private record DeviceRow(long id, String imei, String status) {
    }

    /** {@code from} is null for "since ever", {@code to} is null for the open (current) assignment. */
    private record Assignment(long tenantId, Long vehicleId, Instant from, Instant to) {
        boolean covers(Instant time) {
            return (from == null || !time.isBefore(from)) && (to == null || time.isBefore(to));
        }
    }

    private record StoredLatest(long tenantId, Instant deviceTime) {
    }

    private record Key(long deviceId, Instant deviceTime, int eventIoId) {
    }

    /** A record that passed every check, with where it belongs. */
    private record Accepted(TelemetryRecord record, long deviceId, Assignment assignment, Instant time, Clean clean) {
    }

    /** The values of a record cut to what the columns can hold. */
    private record Clean(Double lat, Double lon, boolean fixValid, double speedKmh, Integer course, Integer satellites,
                         Integer priority, Integer extVoltageMv, Map<String, Object> readings) {

        static Clean of(TelemetryRecord record) {
            Double lat = record.lat();
            Double lon = record.lon();
            boolean position = lat != null && lon != null && Math.abs(lat) <= 90 && Math.abs(lon) <= 180;
            double speed = record.speedKmh();
            Long voltage = record.longReading("ext_voltage_mv");
            Map<String, Object> readings = record.readings();
            if (readings.size() > MAX_READINGS) {
                Map<String, Object> kept = new LinkedHashMap<>();
                readings.entrySet().stream().limit(MAX_READINGS).forEach(e -> kept.put(e.getKey(), e.getValue()));
                kept.put("readings_dropped", readings.size() - MAX_READINGS);
                readings = kept;
            }
            return new Clean(
                    position ? lat : null,
                    position ? lon : null,
                    position && record.fixValid(),
                    Double.isFinite(speed) && speed > 0 ? Math.min(speed, 2000) : 0,
                    record.courseDeg() == null ? null : Math.floorMod(record.courseDeg(), 360),
                    record.satellites() == null ? null : Math.clamp(record.satellites(), 0, 255),
                    record.priority() == null ? null : Math.clamp(record.priority(), 0, 255),
                    voltage == null || voltage < 0 || voltage > Integer.MAX_VALUE ? null : voltage.intValue(),
                    readings);
        }
    }

    private Batch store(List<TelemetryRecord> ordered) {
        Batch batch = new Batch();
        Instant latestAllowed = clock.instant().plus(FUTURE_TOLERANCE);

        TreeSet<String> imeis = new TreeSet<>();
        for (TelemetryRecord record : ordered) {
            if (IMEI.matcher(record.imei()).matches()) {
                imeis.add(record.imei());
            }
        }
        // 1. Lock the trackers, in a fixed order.
        Map<String, DeviceRow> devices = new HashMap<>();
        if (!imeis.isEmpty()) {
            db.jdbc().sql("""
                            SELECT id, imei, status FROM device WHERE imei = ANY(CAST(:imeis AS text[]))
                            ORDER BY id FOR NO KEY UPDATE""")
                    .param("imeis", "{" + String.join(",", imeis) + "}")
                    .query((rs, n) -> new DeviceRow(rs.getLong("id"), rs.getString("imei"), rs.getString("status")))
                    .list().forEach(device -> devices.put(device.imei(), device));
        }
        // 2. Their assignment history and live rows. Both only change under the lock just taken.
        Map<Long, List<Assignment>> assignments = new HashMap<>();
        Map<Long, StoredLatest> stored = new HashMap<>();
        if (!devices.isEmpty()) {
            String ids = "{" + String.join(",", devices.values().stream().map(d -> Long.toString(d.id())).sorted().toList()) + "}";
            db.jdbc().sql("""
                            SELECT 'A' AS kind, device_id, tenant_id, vehicle_id,
                                   NULLIF(valid_from, '-infinity') AS t1, valid_to AS t2
                            FROM device_assignment WHERE device_id = ANY(CAST(:ids AS bigint[]))
                            UNION ALL
                            SELECT 'L', device_id, tenant_id, NULL, device_time, NULL
                            FROM device_latest WHERE device_id = ANY(CAST(:ids AS bigint[]))""")
                    .param("ids", ids)
                    .query((rs, n) -> {
                        long deviceId = rs.getLong("device_id");
                        OffsetDateTime t1 = rs.getObject("t1", OffsetDateTime.class);
                        OffsetDateTime t2 = rs.getObject("t2", OffsetDateTime.class);
                        if ("A".equals(rs.getString("kind"))) {
                            assignments.computeIfAbsent(deviceId, id -> new ArrayList<>()).add(new Assignment(
                                    rs.getLong("tenant_id"), rs.getObject("vehicle_id", Long.class),
                                    t1 == null ? null : t1.toInstant(), t2 == null ? null : t2.toInstant()));
                        } else {
                            stored.put(deviceId, new StoredLatest(rs.getLong("tenant_id"), t1.toInstant()));
                        }
                        return deviceId;
                    })
                    .list();
        }

        // 3. Decide where each record belongs.
        List<Accepted> accepted = new ArrayList<>();
        Map<Key, Accepted> byKey = new HashMap<>();
        for (TelemetryRecord record : ordered) {
            DeviceRow device = devices.get(record.imei());
            if (device == null) {
                batch.quarantined += quarantine(record, "UNKNOWN_IMEI");
                continue;
            }
            // A tracker in stock has no business sending. A retired one may still have records from before it was
            // retired on their way (a backlog, the tailer): its closed assignment decides, below.
            if ("STOCK".equals(device.status())) {
                batch.quarantined += quarantine(record, "DEVICE_NOT_ACTIVE");
                continue;
            }
            if (record.deviceTime().isBefore(EARLIEST_VALID) || record.deviceTime().isAfter(latestAllowed)) {
                batch.quarantined += quarantine(record, "BAD_TIMESTAMP");
                continue;
            }
            // The database keeps microseconds; cut here so that what comes back matches what was sent.
            Instant time = record.deviceTime().truncatedTo(ChronoUnit.MICROS);
            Assignment assignment = assignments.getOrDefault(device.id(), List.of()).stream()
                    .filter(a -> a.covers(time))
                    .max(Comparator.comparing((Assignment a) -> a.from() == null ? Instant.MIN : a.from()))
                    .orElse(null);
            if (assignment == null) {
                batch.quarantined += quarantine(record, "NO_ASSIGNMENT");
                continue;
            }
            Accepted candidate = new Accepted(record, device.id(), assignment, time, Clean.of(record));
            if (byKey.putIfAbsent(new Key(device.id(), time, record.eventIoId()), candidate) == null) {
                accepted.add(candidate);
            } else {
                batch.duplicates++; // the same record twice in one call
            }
        }
        if (accepted.isEmpty()) {
            return batch;
        }

        // 4. All positions in one statement.
        ArrayNode rows = json.createArrayNode();
        for (Accepted a : accepted) {
            TelemetryRecord record = a.record();
            Clean clean = a.clean();
            ObjectNode row = rows.addObject();
            row.put("t", a.assignment().tenantId());
            row.put("d", a.deviceId());
            row.put("v", a.assignment().vehicleId());
            row.put("dt", a.time().toString());
            row.put("st", record.serverTime().toString());
            row.put("lat", clean.lat());
            row.put("lon", clean.lon());
            row.put("alt", record.altitudeM());
            row.put("sp", clean.speedKmh());
            row.put("co", clean.course());
            row.put("sa", clean.satellites());
            row.put("fx", clean.fixValid());
            row.put("ev", record.eventIoId());
            row.put("pr", clean.priority());
            row.put("ig", record.booleanReading("ignition"));
            row.put("mv", record.booleanReading("movement"));
            row.put("od", record.longReading("odometer_m"));
            row.put("xv", clean.extVoltageMv());
            row.set("rd", json.valueToTree(clean.readings()));
            row.put("src", record.source().name());
            row.put("ref", record.sourceRef());
        }
        Map<Key, Long> inserted = new HashMap<>();
        db.jdbc().sql("""
                        INSERT INTO position (tenant_id, device_id, vehicle_id, device_time, server_time, lat, lon,
                            altitude_m, speed_kmh, course, satellites, fix_valid, event_io_id, priority, ignition,
                            movement, odometer_m, ext_voltage_mv, readings, source, source_ref)
                        SELECT r.t, r.d, r.v, r.dt, r.st, r.lat, r.lon, r.alt, r.sp, r.co, r.sa, r.fx, r.ev, r.pr, r.ig,
                               r.mv, r.od, r.xv, r.rd, r.src, r.ref
                        FROM jsonb_to_recordset(CAST(:rows AS jsonb)) AS r(t bigint, d bigint, v bigint, dt timestamptz,
                            st timestamptz, lat double precision, lon double precision, alt int, sp real, co smallint,
                            sa smallint, fx boolean, ev int, pr smallint, ig boolean, mv boolean, od bigint, xv int,
                            rd jsonb, src text, ref text)
                        ON CONFLICT (device_id, device_time, event_io_id) DO NOTHING
                        RETURNING device_id, device_time, event_io_id, ingest_seq""")
                .param("rows", toJson(rows))
                .query((rs, n) -> inserted.put(
                        new Key(rs.getLong("device_id"), rs.getObject("device_time", OffsetDateTime.class).toInstant(),
                                rs.getInt("event_io_id")),
                        rs.getLong("ingest_seq")))
                .list();

        // 5. What the new rows change for each tracker.
        Map<Long, DeviceWork> work = new TreeMap<>();
        for (Accepted a : accepted) { // in device-time order per tracker
            Long seq = inserted.get(new Key(a.deviceId(), a.time(), a.record().eventIoId()));
            if (seq == null) {
                batch.duplicates++;
                continue;
            }
            batch.ingested.add(new Ingested(seq, a.assignment().tenantId(), a.deviceId(), a.assignment().vehicleId(), a.record()));
            work.computeIfAbsent(a.deviceId(), id -> new DeviceWork(id, stored.get(id))).add(a);
        }
        if (!work.isEmpty()) {
            apply(work);
        }
        return batch;
    }

    /** What one call changes for one tracker. */
    private static final class DeviceWork {
        final long deviceId;
        final StoredLatest stored;
        Instant lastSeen;
        Assignment current;
        /** The newest record of the current assignment that is newer than the stored live row, if any. */
        Accepted newest;
        /** The newest such record that has a position. */
        Accepted fix;
        Boolean ignition;
        Boolean movement;
        final Map<String, Object> readings = new LinkedHashMap<>();
        final Map<String, Seen> seen = new TreeMap<>();

        DeviceWork(long deviceId, StoredLatest stored) {
            this.deviceId = deviceId;
            this.stored = stored;
        }

        void add(Accepted a) {
            if (lastSeen == null || a.time().isAfter(lastSeen)) {
                lastSeen = a.time();
            }
            // Only the current assignment owns the live rows: a late backlog from a previous client must not touch them.
            if (a.assignment().to() != null) {
                return;
            }
            current = a.assignment();
            a.clean().readings().forEach((key, value) -> seen.merge(key, new Seen(a.time(), a.time(), value), Seen::merge));
            // The live row only moves forward: records older than what it already shows change nothing in it.
            boolean sameClient = stored != null && stored.tenantId() == a.assignment().tenantId();
            if (sameClient && !a.time().isAfter(stored.deviceTime())) {
                return;
            }
            newest = a;
            if (a.clean().lat() != null) {
                fix = a;
            }
            Boolean ign = a.record().booleanReading("ignition");
            Boolean mov = a.record().booleanReading("movement");
            ignition = ign != null ? ign : ignition;
            movement = mov != null ? mov : movement;
            readings.putAll(a.clean().readings()); // in time order, so later values overwrite
        }
    }

    private record Seen(Instant first, Instant last, Object value) {
        Seen merge(Seen other) {
            return new Seen(first.isBefore(other.first) ? first : other.first,
                    last.isAfter(other.last) ? last : other.last,
                    other.last.isAfter(last) ? other.value : value);
        }
    }

    private void apply(Map<Long, DeviceWork> work) {
        ArrayNode seen = json.createArrayNode();
        ArrayNode latest = json.createArrayNode();
        ArrayNode io = json.createArrayNode();
        for (DeviceWork device : work.values()) {
            seen.addObject().put("id", device.deviceId).put("t", device.lastSeen.toString());
            if (device.newest != null) {
                Accepted newest = device.newest;
                ObjectNode row = latest.addObject();
                row.put("d", device.deviceId);
                row.put("t", newest.assignment().tenantId());
                row.put("v", newest.assignment().vehicleId());
                row.put("dt", newest.time().toString());
                row.put("st", newest.record().serverTime().toString());
                row.put("lat", device.fix == null ? null : device.fix.clean().lat());
                row.put("lon", device.fix == null ? null : device.fix.clean().lon());
                row.put("ft", device.fix == null ? null : device.fix.time().toString());
                row.put("sp", newest.clean().speedKmh());
                row.put("co", newest.clean().course());
                row.put("sa", newest.clean().satellites());
                row.put("fx", newest.clean().fixValid());
                row.put("ig", device.ignition);
                row.put("mv", device.movement);
                row.set("rd", json.valueToTree(device.readings));
            }
            if (device.current != null) {
                device.seen.forEach((key, s) -> io.addObject()
                        .put("d", device.deviceId)
                        .put("k", key)
                        .put("t", device.current.tenantId())
                        .put("f", s.first().toString())
                        .put("l", s.last().toString())
                        .set("v", json.valueToTree(s.value())));
            }
        }
        // device_io_seen is a list of what a tracker sends, not a live value: a row is rewritten when the reading is
        // new, when the tracker changed client, or when ten minutes have passed, not for every record.
        db.jdbc().sql("""
                        WITH seen AS (
                            -- last_seen is the newest record's own time; last_received_at is when anything last
                            -- arrived, which is what "offline" is judged by (a backlog has old record times).
                            UPDATE device d SET last_seen = GREATEST(d.last_seen, r.t), last_received_at = now()
                            FROM jsonb_to_recordset(CAST(:seen AS jsonb)) AS r(id bigint, t timestamptz)
                            WHERE d.id = r.id
                        ), latest AS (
                            INSERT INTO device_latest (device_id, tenant_id, vehicle_id, device_time, server_time, lat, lon,
                                fix_time, speed_kmh, course, satellites, fix_valid, ignition, movement, readings, updated_at)
                            SELECT r.d, r.t, r.v, r.dt, r.st, r.lat, r.lon, r.ft, r.sp, r.co, r.sa, r.fx, r.ig, r.mv, r.rd, now()
                            FROM jsonb_to_recordset(CAST(:latest AS jsonb)) AS r(d bigint, t bigint, v bigint,
                                dt timestamptz, st timestamptz, lat double precision, lon double precision, ft timestamptz,
                                sp real, co smallint, sa smallint, fx boolean, ig boolean, mv boolean, rd jsonb)
                            ON CONFLICT (device_id) DO UPDATE SET
                                tenant_id = EXCLUDED.tenant_id,
                                vehicle_id = EXCLUDED.vehicle_id,
                                device_time = EXCLUDED.device_time,
                                server_time = EXCLUDED.server_time,
                                lat = CASE WHEN device_latest.tenant_id = EXCLUDED.tenant_id
                                           THEN COALESCE(EXCLUDED.lat, device_latest.lat) ELSE EXCLUDED.lat END,
                                lon = CASE WHEN device_latest.tenant_id = EXCLUDED.tenant_id
                                           THEN COALESCE(EXCLUDED.lon, device_latest.lon) ELSE EXCLUDED.lon END,
                                fix_time = CASE WHEN device_latest.tenant_id = EXCLUDED.tenant_id
                                                THEN COALESCE(EXCLUDED.fix_time, device_latest.fix_time)
                                                ELSE EXCLUDED.fix_time END,
                                speed_kmh = EXCLUDED.speed_kmh,
                                course = EXCLUDED.course,
                                satellites = EXCLUDED.satellites,
                                fix_valid = EXCLUDED.fix_valid,
                                ignition = CASE WHEN device_latest.tenant_id = EXCLUDED.tenant_id
                                                THEN COALESCE(EXCLUDED.ignition, device_latest.ignition)
                                                ELSE EXCLUDED.ignition END,
                                movement = CASE WHEN device_latest.tenant_id = EXCLUDED.tenant_id
                                                THEN COALESCE(EXCLUDED.movement, device_latest.movement)
                                                ELSE EXCLUDED.movement END,
                                readings = CASE WHEN device_latest.tenant_id = EXCLUDED.tenant_id
                                                THEN device_latest.readings || EXCLUDED.readings
                                                ELSE EXCLUDED.readings END,
                                updated_at = now()
                            WHERE EXCLUDED.device_time > device_latest.device_time
                               OR device_latest.tenant_id <> EXCLUDED.tenant_id
                        )
                        INSERT INTO device_io_seen (device_id, semantic_key, tenant_id, first_seen, last_seen, sample_value)
                        SELECT r.d, r.k, r.t, r.f, r.l, r.v
                        FROM jsonb_to_recordset(CAST(:io AS jsonb)) AS r(d bigint, k text, t bigint, f timestamptz,
                            l timestamptz, v jsonb)
                        ON CONFLICT (device_id, semantic_key) DO UPDATE SET
                            tenant_id = EXCLUDED.tenant_id,
                            first_seen = CASE WHEN device_io_seen.tenant_id = EXCLUDED.tenant_id
                                              THEN LEAST(device_io_seen.first_seen, EXCLUDED.first_seen)
                                              ELSE EXCLUDED.first_seen END,
                            last_seen = CASE WHEN device_io_seen.tenant_id = EXCLUDED.tenant_id
                                             THEN GREATEST(device_io_seen.last_seen, EXCLUDED.last_seen)
                                             ELSE EXCLUDED.last_seen END,
                            sample_value = CASE WHEN device_io_seen.tenant_id <> EXCLUDED.tenant_id
                                                  OR EXCLUDED.last_seen >= device_io_seen.last_seen
                                                THEN EXCLUDED.sample_value ELSE device_io_seen.sample_value END
                        WHERE device_io_seen.tenant_id <> EXCLUDED.tenant_id
                           OR EXCLUDED.first_seen < device_io_seen.first_seen
                           OR EXCLUDED.last_seen >= device_io_seen.last_seen + interval '10 minutes'""")
                .param("seen", toJson(seen))
                .param("latest", toJson(latest))
                .param("io", toJson(io))
                .update();
    }

    // ---------------------------------------------------------------------------------------------- quarantine

    private int quarantine(TelemetryRecord record, String reason) {
        quarantine(record.source().name(), record.imei(), reason, record.deviceTime(), record);
        return 1;
    }

    /** The same payload for the same reason is kept once, however often a feeder delivers it. */
    private void quarantine(String source, String imei, String reason, Instant deviceTime, Object payload) {
        boolean sane = deviceTime != null && deviceTime.isAfter(SANE_FROM) && deviceTime.isBefore(SANE_TO);
        db.jdbc().sql("""
                        INSERT INTO position_quarantine (source, imei, reason, device_time, payload)
                        VALUES (:s, :imei, :reason, :t, CAST(:p AS jsonb))
                        ON CONFLICT DO NOTHING""")
                .param("s", source)
                .param("imei", printable(imei))
                .param("reason", reason)
                .param("t", sane ? deviceTime.atOffset(ZoneOffset.UTC) : null)
                .param("p", toJson(payload))
                .update();
    }

    /** Text from outside, made safe for a text column: no control characters, and not endless. */
    private static String printable(String text) {
        if (text == null) {
            return null;
        }
        String cleaned = text.chars().allMatch(c -> c >= 0x20 && c != 0x7f) ? text : text.replaceAll("\\p{Cntrl}", "");
        return cleaned.length() <= 64 ? cleaned : cleaned.substring(0, 64);
    }

    /** JSON for a jsonb column. PostgreSQL does not accept the NUL character in text, so it is removed. */
    private String toJson(Object value) {
        try {
            String text = json.writeValueAsString(value);
            return text.contains("\\u0000") ? json.writeValueAsString(withoutNul(json.readTree(text))) : text;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot serialise telemetry", e);
        }
    }

    private JsonNode withoutNul(JsonNode node) {
        if (node.isTextual()) {
            return TextNode.valueOf(node.textValue().replace("\u0000", ""));
        }
        if (node.isArray()) {
            ArrayNode copy = json.createArrayNode();
            node.forEach(element -> copy.add(withoutNul(element)));
            return copy;
        }
        if (node.isObject()) {
            ObjectNode copy = json.createObjectNode();
            node.fields().forEachRemaining(field ->
                    copy.set(field.getKey().replace("\u0000", ""), withoutNul(field.getValue())));
            return copy;
        }
        return node;
    }
}
