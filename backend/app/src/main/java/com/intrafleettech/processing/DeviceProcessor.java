package com.intrafleettech.processing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import com.intrafleettech.processing.Outputs.EventKey;
import com.intrafleettech.processing.Outputs.EventRow;
import com.intrafleettech.processing.Outputs.TagKey;
import com.intrafleettech.processing.Outputs.TagSeen;
import com.intrafleettech.processing.Outputs.TripRow;
import com.intrafleettech.processing.Outputs.VisitKey;
import com.intrafleettech.processing.Outputs.VisitRow;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Runs the {@link Engine} over one tracker's positions and stores the result (progress.md P3-1).
 *
 * <p>One run is one transaction on the system role. It starts by locking the tracker's {@code device_state} row,
 * so one worker at a time processes a tracker, on this server or any other. Then:
 * <ul>
 *   <li><b>Forward</b>, when every position that arrived since the last run is later than the last one folded:
 *       continue from the saved state.</li>
 *   <li><b>Rewind</b>, when a position arrived that is not (a backlog uploaded after a coverage gap), or when the
 *       tracker's stored positions changed owner, or when staff asked: go back to the newest checkpoint at or
 *       before that point, write the rows that checkpoint describes, fold everything after it again, and remove
 *       the trips and events from that point on that the replay no longer produces.</li>
 * </ul>
 * Rows are written by natural key, so a replay rewrites the same rows: ids stay, acknowledgements stay. State,
 * rows and the new position in the stream are committed together or not at all.
 *
 * <p>A run never waits on ingest and ingest never waits on a run: they share no lock. A run reads only positions
 * up to the highest sequence number it saw when it started; later ones are for the next run.
 */
@Service
public class DeviceProcessor {

    public enum Outcome {
        /** Nothing new. */
        IDLE,
        /** Processed. */
        DONE,
        /** A rewind is needed but positions are still arriving; try again shortly. */
        DEFERRED
    }

    public record Result(Outcome outcome, boolean rewound, int positions, int tripsWritten, int eventsWritten) {
        static final Result IDLE = new Result(Outcome.IDLE, false, 0, 0, 0);
        static final Result DEFERRED = new Result(Outcome.DEFERRED, false, 0, 0, 0);
    }

    private static final Logger log = LoggerFactory.getLogger(DeviceProcessor.class);
    private static final Pattern TAG = Pattern.compile("[0-9A-F]{16}");
    private static final int NO_EVENT = Integer.MIN_VALUE;

    private final SystemDb db;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final Duration rewindQuiet;
    private final Duration rewindMaxWait;
    private final Duration checkpointEvery;
    private final int pageSize;

    public DeviceProcessor(SystemDb db, ObjectMapper json, MeterRegistry meters, IftProperties properties) {
        this.db = db;
        this.json = json;
        this.meters = meters;
        IftProperties.Processing processing = properties.processing();
        this.rewindQuiet = processing == null || processing.rewindQuiet() == null ? Duration.ofSeconds(30) : processing.rewindQuiet();
        this.rewindMaxWait = processing == null || processing.rewindMaxWait() == null ? Duration.ofMinutes(2) : processing.rewindMaxWait();
        this.checkpointEvery = processing == null || processing.checkpointEvery() == null ? Duration.ofHours(1) : processing.checkpointEvery();
        this.pageSize = processing == null || processing.pageSize() <= 0 ? 5_000 : processing.pageSize();
    }

    /**
     * Asks for the tracker to be derived again from {@code from} (null: from its first position). Joins the
     * caller's transaction if there is one, so the request commits with the change that made it necessary.
     */
    public void request(long deviceId, Instant from, String reason) {
        db.jdbc().sql("INSERT INTO processing_request (device_id, from_time, reason) VALUES (:d, :from, :reason)")
                .param("d", deviceId).param("from", utc(from)).param("reason", reason).update();
    }

    /** Processes whatever is outstanding for the tracker. */
    public Result process(long deviceId) {
        return process(deviceId, false);
    }

    /** As {@link #process(long)}; with {@code now} a rewind does not wait for the tracker to go quiet. */
    public Result process(long deviceId, boolean now) {
        Result result = db.tx().execute(status -> run(deviceId, now));
        meters.counter("ift.processing.runs", "outcome", result.outcome().name()).increment();
        if (result.outcome() == Outcome.DONE) {
            meters.counter("ift.processing.positions").increment(result.positions());
            if (result.rewound()) {
                meters.counter("ift.processing.rewinds").increment();
            }
        }
        return result;
    }

    // ------------------------------------------------------------------------------------------------ one run

    private record StateRow(long lastSeq, Instant frontierTime, Integer frontierEvent, int version, String state,
                            Instant lastCheckpoint, long generation) {
    }

    private record Arrived(long count, Long maxSeq, Instant firstInsert, Instant lastInsert, Instant firstServerTime,
                           Instant dbNow) {
    }

    private record Key(Instant time, int event) {
        boolean notAfter(Instant otherTime, int otherEvent) {
            int byTime = time.compareTo(otherTime);
            return byTime < 0 || (byTime == 0 && event <= otherEvent);
        }
    }

    private record Request(long id, Instant from) {
    }

    private Result run(long deviceId, boolean now) {
        String ignitionSource = db.jdbc().sql("SELECT ignition_source FROM device WHERE id = :d").param("d", deviceId)
                .query(String.class).optional().orElse(null);
        if (ignitionSource == null) {
            return Result.IDLE; // no such tracker
        }
        db.jdbc().sql("""
                        INSERT INTO device_state (device_id, state_version, state) VALUES (:d, :v, '{}'::jsonb)
                        ON CONFLICT (device_id) DO NOTHING""")
                .param("d", deviceId).param("v", EngineState.VERSION).update();
        StateRow row = db.jdbc().sql("""
                        SELECT last_processed_seq, frontier_time, frontier_event, state_version, state::text AS state,
                               last_checkpoint_at, generation
                        FROM device_state WHERE device_id = :d FOR UPDATE""")
                .param("d", deviceId)
                .query((rs, n) -> new StateRow(rs.getLong("last_processed_seq"), instant(rs, "frontier_time"),
                        (Integer) rs.getObject("frontier_event"), rs.getInt("state_version"), rs.getString("state"),
                        instant(rs, "last_checkpoint_at"), rs.getLong("generation")))
                .single();

        List<Request> requests = db.jdbc().sql("SELECT id, from_time FROM processing_request WHERE device_id = :d")
                .param("d", deviceId)
                .query((rs, n) -> new Request(rs.getLong("id"), instant(rs, "from_time"))).list();
        Arrived arrived = db.jdbc().sql("""
                        SELECT count(*) AS n, max(ingest_seq) AS max_seq, min(inserted_at) AS first_insert,
                               max(inserted_at) AS last_insert,
                               min(server_time) AS first_server_time, now() AS db_now
                        FROM position WHERE device_id = :d AND ingest_seq > :seq""")
                .param("d", deviceId).param("seq", row.lastSeq())
                .query((rs, n) -> new Arrived(rs.getLong("n"), (Long) rs.getObject("max_seq"), instant(rs, "first_insert"),
                        instant(rs, "last_insert"),
                        instant(rs, "first_server_time"), instant(rs, "db_now")))
                .single();
        boolean versionOk = row.version() == EngineState.VERSION;
        if (arrived.count() == 0 && requests.isEmpty() && versionOk) {
            return Result.IDLE;
        }
        long upToSeq = arrived.maxSeq() == null ? row.lastSeq() : arrived.maxSeq();
        boolean hasFrontier = row.frontierTime() != null;

        // Where the earliest new position lies relative to what has been folded.
        Key earliest = arrived.count() == 0 ? null : db.jdbc().sql("""
                        SELECT device_time, event_io_id FROM position WHERE device_id = :d AND ingest_seq > :seq
                        ORDER BY device_time, event_io_id LIMIT 1""")
                .param("d", deviceId).param("seq", row.lastSeq())
                .query((rs, n) -> new Key(instant(rs, "device_time"), rs.getInt("event_io_id"))).single();
        boolean late = hasFrontier && earliest != null && earliest.notAfter(row.frontierTime(), row.frontierEvent());

        // Requests that reach back into what has been folded. One that starts after the frontier asks for nothing:
        // those positions are still to come.
        boolean requested = false;
        boolean fromBeginning = !versionOk;
        Instant rewindTo = late ? earliest.time() : null;
        for (Request request : requests) {
            if (!hasFrontier) {
                continue;
            }
            if (request.from() == null) {
                requested = true;
                fromBeginning = true;
            } else if (!request.from().isAfter(row.frontierTime())) {
                requested = true;
                rewindTo = rewindTo == null || request.from().isBefore(rewindTo) ? request.from() : rewindTo;
            }
        }
        boolean rewind = hasFrontier && (late || requested || !versionOk);

        // A backlog arrives in bursts, and each burst would rewind again: wait until the tracker has been quiet.
        // Not for ever: a tracker that reports more often than the quiet period never goes quiet, and while the
        // run is put off nothing of that tracker is processed, its in-order positions included.
        if (rewind && !requested && versionOk && !now && arrived.lastInsert() != null
                && arrived.lastInsert().plus(rewindQuiet).isAfter(arrived.dbNow())
                && arrived.firstInsert().plus(rewindMaxWait).isAfter(arrived.dbNow())) {
            return Result.DEFERRED;
        }

        EngineState state;
        Instant lastCheckpoint;
        Instant startTime;
        int startEvent;
        Instant previousTime;
        Instant sweepFrom = null;
        long generation = row.generation();
        Outputs out = new Outputs();
        SettingsCache settings = new SettingsCache(Settings.IgnitionSource.valueOf(ignitionSource));

        if (rewind) {
            generation++;
            Checkpoint checkpoint = fromBeginning ? null : db.jdbc().sql("""
                            SELECT boundary, state::text AS state FROM device_checkpoint
                            WHERE device_id = :d AND boundary <= :t AND state_version = :v
                            ORDER BY boundary DESC LIMIT 1""")
                    .param("d", deviceId).param("t", utc(rewindTo)).param("v", EngineState.VERSION)
                    .query((rs, n) -> new Checkpoint(instant(rs, "boundary"), rs.getString("state")))
                    .optional().orElse(null);
            if (checkpoint == null) {
                db.jdbc().sql("DELETE FROM device_checkpoint WHERE device_id = :d").param("d", deviceId).update();
                state = new EngineState();
                lastCheckpoint = null;
                startTime = Instant.EPOCH;
                sweepFrom = Instant.EPOCH;
            } else {
                db.jdbc().sql("DELETE FROM device_checkpoint WHERE device_id = :d AND boundary > :b")
                        .param("d", deviceId).param("b", utc(checkpoint.boundary())).update();
                state = read(checkpoint.state());
                lastCheckpoint = checkpoint.boundary();
                startTime = checkpoint.boundary();
                sweepFrom = checkpoint.boundary();
                // Rows that started before the checkpoint and were still changing go back to what they were then.
                Engine.reemit(state, settings, out);
            }
            startEvent = NO_EVENT;
            previousTime = null;
        } else {
            state = hasFrontier && versionOk ? read(row.state()) : new EngineState();
            lastCheckpoint = row.lastCheckpoint();
            startTime = hasFrontier ? row.frontierTime() : Instant.EPOCH;
            startEvent = hasFrontier ? row.frontierEvent() : NO_EVENT;
            previousTime = row.frontierTime();
        }

        // ---- fold
        List<Checkpoint> checkpoints = new ArrayList<>();
        Instant frontierTime = row.frontierTime();
        Integer frontierEvent = row.frontierEvent();
        if (rewind) {
            // If nothing lies after the checkpoint the frontier is the checkpoint itself.
            frontierTime = null;
            frontierEvent = null;
        }
        int folded = 0;
        Instant pageTime = startTime;
        int pageEvent = startEvent;
        while (true) {
            List<Pos> page = page(deviceId, upToSeq, pageTime, pageEvent);
            for (Pos p : page) {
                if (lastCheckpoint == null) {
                    lastCheckpoint = p.time();
                } else if ((previousTime == null || p.time().isAfter(previousTime))
                        && !p.time().isBefore(lastCheckpoint.plus(checkpointEvery))) {
                    // The state before the first position of a new moment: valid for any later arrival at or
                    // after that moment.
                    checkpoints.add(new Checkpoint(p.time(), write(state)));
                    lastCheckpoint = p.time();
                }
                Engine.fold(state, p, settings, out);
                previousTime = p.time();
                frontierTime = p.time();
                frontierEvent = p.eventIoId();
            }
            folded += page.size();
            if (page.size() < pageSize) {
                break;
            }
            pageTime = frontierTime;
            pageEvent = frontierEvent;
        }
        if (rewind && frontierTime == null) {
            // Everything at or after the checkpoint is gone (cannot happen while positions are never deleted, but
            // the state must stay consistent if it does): the engine stands where the checkpoint stood.
            frontierTime = state.lastTime == 0 ? null : Instant.ofEpochMilli(state.lastTime);
            frontierEvent = state.lastTime == 0 ? null : Integer.MAX_VALUE;
        }

        // ---- write
        Map<TagKey, Long> drivers = resolveTags(out);
        int trips = writeTrips(deviceId, generation, out, drivers);
        int events = writeEvents(deviceId, generation, out, drivers);
        writeVisits(deviceId, generation, out);
        if (rewind) {
            db.jdbc().sql("DELETE FROM geofence_visit WHERE device_id = :d AND enter_time >= :from AND generation <> :g")
                    .param("d", deviceId).param("from", utc(sweepFrom)).param("g", generation).update();
            db.jdbc().sql("DELETE FROM trip WHERE device_id = :d AND start_time >= :from AND generation <> :g")
                    .param("d", deviceId).param("from", utc(sweepFrom)).param("g", generation).update();
            // OFFLINE events come from the clock, not from positions: a replay neither makes nor removes them.
            db.jdbc().sql("""
                            DELETE FROM event WHERE device_id = :d AND start_time >= :from AND generation <> :g
                              AND type <> 'OFFLINE'""")
                    .param("d", deviceId).param("from", utc(sweepFrom)).param("g", generation).update();
        }
        for (Checkpoint checkpoint : checkpoints) {
            db.jdbc().sql("""
                            INSERT INTO device_checkpoint (device_id, boundary, state_version, state)
                            VALUES (:d, :b, :v, CAST(:s AS jsonb))
                            ON CONFLICT (device_id, boundary) DO UPDATE SET state_version = EXCLUDED.state_version,
                                state = EXCLUDED.state""")
                    .param("d", deviceId).param("b", utc(checkpoint.boundary())).param("v", EngineState.VERSION)
                    .param("s", checkpoint.state()).update();
        }
        db.jdbc().sql("""
                        UPDATE device_state SET last_processed_seq = :seq, frontier_time = :ft, frontier_event = :fe,
                            state_version = :v, state = CAST(:s AS jsonb), last_checkpoint_at = :ck, generation = :g,
                            rewinds = rewinds + :r, updated_at = now()
                        WHERE device_id = :d""")
                .param("seq", upToSeq).param("ft", utc(frontierTime)).param("fe", frontierEvent)
                .param("v", EngineState.VERSION).param("s", write(state)).param("ck", utc(lastCheckpoint))
                .param("g", generation).param("r", rewind ? 1 : 0).param("d", deviceId).update();
        if (!requests.isEmpty()) {
            db.jdbc().sql("DELETE FROM processing_request WHERE id IN (:ids)")
                    .param("ids", requests.stream().map(Request::id).toList()).update();
        }

        // ---- the live row, last, so its lock is held only for a moment (ingest writes the same row)
        boolean dataArrived = arrived.count() > 0;
        if (dataArrived) {
            db.jdbc().sql("""
                            UPDATE event SET end_time = GREATEST(start_time, :t), updated_at = now()
                            WHERE device_id = :d AND type = 'OFFLINE' AND end_time IS NULL""")
                    .param("t", utc(arrived.firstServerTime())).param("d", deviceId).update();
        }
        if (state.lastTime != 0) {
            db.jdbc().sql("""
                            UPDATE device_latest SET status = :status, status_since = :since, driver_tag = :tag,
                                offline_since = CASE WHEN :arrived THEN NULL ELSE offline_since END
                            WHERE device_id = :d AND tenant_id = :tenant""")
                    .param("status", state.status).param("since", utc(Instant.ofEpochMilli(state.statusSince)))
                    .param("tag", state.tag)
                    .param("arrived", dataArrived).param("d", deviceId).param("tenant", state.tenantId).update();
        }
        if (rewind) {
            log.info("Tracker {}: rewound to {} and folded {} positions again ({} trips, {} events written)",
                    deviceId, sweepFrom.equals(Instant.EPOCH) ? "the beginning" : sweepFrom, folded, trips, events);
        }
        return new Result(Outcome.DONE, rewind, folded, trips, events);
    }

    private record Checkpoint(Instant boundary, String state) {
    }

    // ------------------------------------------------------------------------------------------------ reading

    /** The next positions after (time, event) in device-time order, among those up to {@code upToSeq}. */
    private List<Pos> page(long deviceId, long upToSeq, Instant afterTime, int afterEvent) {
        return db.jdbc().sql("""
                        SELECT device_time, event_io_id, tenant_id, vehicle_id, lat, lon, speed_kmh, fix_valid, ignition,
                               movement, odometer_m,
                               readings->>'can_mileage_m' AS can_m,
                               readings->>'can_mileage_counted_m' AS can_counted_m,
                               readings->>'driver_tag' AS tag,
                               readings->>'overspeed_kmh' AS overspeed,
                               readings->>'harsh_type' AS harsh_type,
                               readings->>'harsh_value' AS harsh_value,
                               readings->>'unplug' AS unplug
                        FROM position
                        WHERE device_id = :d AND ingest_seq <= :seq AND device_time >= :t
                          AND (device_time, event_io_id) > (:t, :e)
                        ORDER BY device_time, event_io_id LIMIT :n""")
                .param("d", deviceId).param("seq", upToSeq).param("t", utc(afterTime)).param("e", afterEvent)
                .param("n", pageSize)
                .query((rs, n) -> {
                    Double lat = (Double) rs.getObject("lat");
                    Double lon = (Double) rs.getObject("lon");
                    Long can = number(rs.getString("can_m"));
                    String tag = rs.getString("tag");
                    Double harsh = decimal(rs.getString("harsh_type"));
                    String unplug = rs.getString("unplug");
                    return new Pos(
                            instant(rs, "device_time"),
                            rs.getInt("event_io_id"),
                            rs.getLong("tenant_id"),
                            (Long) rs.getObject("vehicle_id"),
                            lat,
                            lon,
                            rs.getDouble("speed_kmh"),
                            rs.getBoolean("fix_valid") && lat != null && lon != null,
                            (Boolean) rs.getObject("ignition"),
                            (Boolean) rs.getObject("movement"),
                            (Long) rs.getObject("odometer_m"),
                            can != null ? can : number(rs.getString("can_counted_m")),
                            tag != null && TAG.matcher(tag).matches() ? tag : null,
                            decimal(rs.getString("overspeed")),
                            harsh == null ? null : (Integer) harsh.intValue(),
                            decimal(rs.getString("harsh_value")),
                            unplug == null ? null : "true".equals(unplug) ? Boolean.TRUE : "false".equals(unplug) ? Boolean.FALSE : null);
                })
                .list();
    }

    /** A reading as a whole number; anything else (text, a fraction beyond a long) counts as absent. */
    private static Long number(String text) {
        Double value = decimal(text);
        return value == null ? null : (Long) Math.round(value);
    }

    private static Double decimal(String text) {
        if (text == null) {
            return null;
        }
        try {
            double value = Double.parseDouble(text);
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------------------------------------- settings

    /** Settings per (client, vehicle), read once per run. */
    private final class SettingsCache implements Engine.SettingsSource {
        private final Settings.IgnitionSource ignitionSource;
        private final Map<List<Object>, Settings> cache = new HashMap<>();
        private final Map<Long, List<Zone>> zones = new HashMap<>();

        SettingsCache(Settings.IgnitionSource ignitionSource) {
            this.ignitionSource = ignitionSource;
        }

        @Override
        public Settings of(long tenantId, Long vehicleId) {
            return cache.computeIfAbsent(java.util.Arrays.asList(tenantId, vehicleId), key -> load(tenantId, vehicleId));
        }

        private Settings load(long tenantId, Long vehicleId) {
            return db.jdbc().sql("""
                            SELECT t.settings::text AS settings, v.speed_limit_kmh, v.requires_driver_tag
                            FROM tenant t LEFT JOIN vehicle v ON v.tenant_id = t.id AND v.id = :v
                            WHERE t.id = :t""")
                    .param("t", tenantId).param("v", vehicleId)
                    .query((rs, n) -> {
                        Settings base = TenantSettings.parse(readTree(rs.getString("settings"))).toSettings();
                        Integer limit = (Integer) rs.getObject("speed_limit_kmh");
                        return (limit == null ? base : base.withSpeedLimit(limit))
                                .withRequiresDriverTag(rs.getBoolean("requires_driver_tag"))
                                .withIgnitionSource(ignitionSource);
                    })
                    .optional().orElse(Settings.DEFAULTS.withIgnitionSource(ignitionSource))
                    .withZones(zones.computeIfAbsent(tenantId, this::zones));
        }

        /** The client's sites, removed ones included: old positions are tested against the sites of their time. */
        private List<Zone> zones(long tenantId) {
            return db.jdbc().sql("""
                            SELECT id, shape, center_lat, center_lon, radius_m, points::text AS points, active_from,
                                   active_until
                            FROM geofence WHERE tenant_id = :t ORDER BY id""")
                    .param("t", tenantId)
                    .query((rs, n) -> {
                        long from = instant(rs, "active_from").toEpochMilli();
                        Instant until = instant(rs, "active_until");
                        Long untilMs = until == null ? null : (Long) until.toEpochMilli();
                        if ("CIRCLE".equals(rs.getString("shape"))) {
                            return Zone.circle(rs.getLong("id"), rs.getDouble("center_lat"), rs.getDouble("center_lon"),
                                    rs.getInt("radius_m"), from, untilMs);
                        }
                        JsonNode corners = readTree(rs.getString("points"));
                        double[] ring = new double[corners.size() * 2];
                        for (int i = 0; i < corners.size(); i++) {
                            ring[2 * i] = corners.get(i).get(0).asDouble();
                            ring[2 * i + 1] = corners.get(i).get(1).asDouble();
                        }
                        return Zone.polygon(rs.getLong("id"), ring, from, untilMs);
                    })
                    .list();
        }
    }

    // ------------------------------------------------------------------------------------------------ writing

    /**
     * The driver of every tag this run refers to. Tags seen in this run are created or refreshed; the others are
     * locked for reading. Either way the tag's row is held until commit, so giving a tag its driver (which updates
     * that row and then the trips that carry the tag) happens entirely before or entirely after this run, never
     * in between. Tags are taken in a fixed order so two runs cannot wait on each other.
     */
    private Map<TagKey, Long> resolveTags(Outputs out) {
        Map<TagKey, TagSeen> wanted = new TreeMap<>(out.tags());
        for (TripRow trip : out.trips().values()) {
            if (trip != null && trip.driverTag() != null) {
                wanted.putIfAbsent(new TagKey(trip.tenantId(), trip.driverTag()), null);
            }
        }
        for (EventRow event : out.events().values()) {
            if (event != null && event.driverTag() != null) {
                wanted.putIfAbsent(new TagKey(event.tenantId(), event.driverTag()), null);
            }
        }
        Map<TagKey, Long> drivers = new HashMap<>();
        for (Map.Entry<TagKey, TagSeen> entry : wanted.entrySet()) {
            TagKey key = entry.getKey();
            TagSeen seen = entry.getValue();
            Long driver;
            if (seen != null) {
                driver = db.jdbc().sql("""
                                INSERT INTO driver_tag (tenant_id, tag_id, first_seen, last_seen)
                                VALUES (:t, :tag, :first, :last)
                                ON CONFLICT (tenant_id, tag_id) DO UPDATE SET
                                    first_seen = LEAST(COALESCE(driver_tag.first_seen, EXCLUDED.first_seen), EXCLUDED.first_seen),
                                    last_seen = GREATEST(COALESCE(driver_tag.last_seen, EXCLUDED.last_seen), EXCLUDED.last_seen)
                                RETURNING driver_id""")
                        .param("t", key.tenantId()).param("tag", key.tag())
                        .param("first", utc(Instant.ofEpochMilli(seen.firstMs())))
                        .param("last", utc(Instant.ofEpochMilli(seen.lastMs())))
                        .query((rs, n) -> (Long) rs.getObject("driver_id")).list().getFirst();
            } else {
                driver = db.jdbc().sql("SELECT driver_id FROM driver_tag WHERE tenant_id = :t AND tag_id = :tag FOR SHARE")
                        .param("t", key.tenantId()).param("tag", key.tag())
                        .query((rs, n) -> (Long) rs.getObject("driver_id")).list().stream()
                        .filter(Objects::nonNull).findFirst().orElse(null);
            }
            drivers.put(key, driver);
        }
        return drivers;
    }

    private int writeTrips(long deviceId, long generation, Outputs out, Map<TagKey, Long> drivers) {
        int written = 0;
        for (Map.Entry<Long, TripRow> entry : out.trips().entrySet()) {
            TripRow trip = entry.getValue();
            if (trip == null) {
                db.jdbc().sql("DELETE FROM trip WHERE device_id = :d AND start_time = :s")
                        .param("d", deviceId).param("s", utc(Instant.ofEpochMilli(entry.getKey()))).update();
                continue;
            }
            // A trip keeps the driver it was first given while it carries the same tag: handing a tag to another
            // driver later must not rewrite who drove in the past.
            db.jdbc().sql("""
                            INSERT INTO trip (tenant_id, vehicle_id, device_id, driver_tag, driver_id, start_time, end_time,
                                start_lat, start_lon, end_lat, end_lon, distance_m, distance_source, max_speed_kmh, idle_s,
                                status, generation)
                            VALUES (:tenant, :vehicle, :d, :tag, :driver, :start, :end, :slat, :slon, :elat, :elon, :m,
                                :source, :max, :idle, :status, :g)
                            ON CONFLICT (device_id, start_time) DO UPDATE SET
                                driver_id = CASE WHEN trip.tenant_id = EXCLUDED.tenant_id
                                                  AND trip.driver_tag IS NOT DISTINCT FROM EXCLUDED.driver_tag
                                                  AND trip.driver_id IS NOT NULL
                                                 THEN trip.driver_id ELSE EXCLUDED.driver_id END,
                                tenant_id = EXCLUDED.tenant_id, vehicle_id = EXCLUDED.vehicle_id,
                                driver_tag = EXCLUDED.driver_tag, end_time = EXCLUDED.end_time,
                                start_lat = EXCLUDED.start_lat, start_lon = EXCLUDED.start_lon,
                                end_lat = EXCLUDED.end_lat, end_lon = EXCLUDED.end_lon,
                                distance_m = EXCLUDED.distance_m, distance_source = EXCLUDED.distance_source,
                                max_speed_kmh = EXCLUDED.max_speed_kmh, idle_s = EXCLUDED.idle_s,
                                status = EXCLUDED.status, generation = EXCLUDED.generation, updated_at = now()""")
                    .param("tenant", trip.tenantId()).param("vehicle", trip.vehicleId()).param("d", deviceId)
                    .param("tag", trip.driverTag())
                    .param("driver", trip.driverTag() == null ? null : drivers.get(new TagKey(trip.tenantId(), trip.driverTag())))
                    .param("start", utc(Instant.ofEpochMilli(trip.startMs())))
                    .param("end", utc(Instant.ofEpochMilli(trip.endMs())))
                    .param("slat", trip.startLat()).param("slon", trip.startLon())
                    .param("elat", trip.endLat()).param("elon", trip.endLon())
                    .param("m", trip.distanceM()).param("source", trip.distanceSource())
                    .param("max", trip.maxSpeedKmh()).param("idle", trip.idleS()).param("status", trip.status())
                    .param("g", generation).update();
            written++;
        }
        return written;
    }

    private int writeEvents(long deviceId, long generation, Outputs out, Map<TagKey, Long> drivers) {
        int written = 0;
        for (Map.Entry<EventKey, EventRow> entry : out.events().entrySet()) {
            EventKey key = entry.getKey();
            EventRow event = entry.getValue();
            OffsetDateTime start = utc(Instant.ofEpochMilli(key.startMs()));
            if (event == null) {
                db.jdbc().sql("DELETE FROM event WHERE device_id = :d AND type = :type AND start_time = :s")
                        .param("d", deviceId).param("type", key.type()).param("s", start).update();
                continue;
            }
            Long driver = event.driverTag() == null ? null : drivers.get(new TagKey(event.tenantId(), event.driverTag()));
            if (event.onlyIfTagUnknown() && driver != null) {
                // The tag has a driver now. An event raised while it had none stays as the record of that moment
                // (a replay must not remove it); a new one is not raised.
                db.jdbc().sql("""
                                UPDATE event SET generation = :g
                                WHERE device_id = :d AND type = :type AND start_time = :s AND tenant_id = :tenant""")
                        .param("g", generation).param("d", deviceId).param("type", key.type()).param("s", start)
                        .param("tenant", event.tenantId()).update();
                continue;
            }
            // An acknowledgement survives a replay, unless the event now belongs to another client.
            db.jdbc().sql("""
                            INSERT INTO event (tenant_id, vehicle_id, device_id, driver_tag, driver_id, type, start_time,
                                end_time, lat, lon, payload, merged_into, generation)
                            VALUES (:tenant, :vehicle, :d, :tag, :driver, :type, :start, :end, :lat, :lon,
                                CAST(:payload AS jsonb), :merged, :g)
                            ON CONFLICT (device_id, type, start_time) DO UPDATE SET
                                driver_id = CASE WHEN event.tenant_id = EXCLUDED.tenant_id
                                                  AND event.driver_tag IS NOT DISTINCT FROM EXCLUDED.driver_tag
                                                  AND event.driver_id IS NOT NULL
                                                 THEN event.driver_id ELSE EXCLUDED.driver_id END,
                                acknowledged_by = CASE WHEN event.tenant_id = EXCLUDED.tenant_id
                                                       THEN event.acknowledged_by END,
                                acknowledged_at = CASE WHEN event.tenant_id = EXCLUDED.tenant_id
                                                       THEN event.acknowledged_at END,
                                tenant_id = EXCLUDED.tenant_id, vehicle_id = EXCLUDED.vehicle_id,
                                driver_tag = EXCLUDED.driver_tag, end_time = EXCLUDED.end_time,
                                lat = EXCLUDED.lat, lon = EXCLUDED.lon, payload = EXCLUDED.payload,
                                merged_into = EXCLUDED.merged_into, generation = EXCLUDED.generation,
                                updated_at = now()""")
                    .param("tenant", event.tenantId()).param("vehicle", event.vehicleId()).param("d", deviceId)
                    .param("tag", event.driverTag()).param("driver", driver).param("type", event.type())
                    .param("start", start)
                    .param("end", event.endMs() == null ? null : utc(Instant.ofEpochMilli(event.endMs())))
                    .param("lat", event.lat()).param("lon", event.lon())
                    .param("payload", write(event.payload()))
                    .param("merged", event.mergedIntoMs() == null ? null : utc(Instant.ofEpochMilli(event.mergedIntoMs())))
                    .param("g", generation).update();
            written++;
        }
        return written;
    }

    private void writeVisits(long deviceId, long generation, Outputs out) {
        for (Map.Entry<VisitKey, VisitRow> entry : out.visits().entrySet()) {
            VisitKey key = entry.getKey();
            VisitRow visit = entry.getValue();
            OffsetDateTime enter = utc(Instant.ofEpochMilli(key.enterMs()));
            if (visit == null) {
                db.jdbc().sql("DELETE FROM geofence_visit WHERE device_id = :d AND geofence_id = :z AND enter_time = :s")
                        .param("d", deviceId).param("z", key.zoneId()).param("s", enter).update();
                continue;
            }
            db.jdbc().sql("""
                            INSERT INTO geofence_visit (tenant_id, geofence_id, vehicle_id, device_id, enter_time, exit_time,
                                generation)
                            VALUES (:tenant, :z, :vehicle, :d, :enter, :exit, :g)
                            ON CONFLICT (device_id, geofence_id, enter_time) DO UPDATE SET
                                tenant_id = EXCLUDED.tenant_id, vehicle_id = EXCLUDED.vehicle_id,
                                exit_time = EXCLUDED.exit_time, generation = EXCLUDED.generation, updated_at = now()""")
                    .param("tenant", visit.tenantId()).param("z", key.zoneId()).param("vehicle", visit.vehicleId())
                    .param("d", deviceId).param("enter", enter)
                    .param("exit", visit.exitMs() == null ? null : utc(Instant.ofEpochMilli(visit.exitMs())))
                    .param("g", generation).update();
        }
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private EngineState read(String state) {
        try {
            return json.readValue(state, EngineState.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored engine state cannot be read", e);
        }
    }

    private JsonNode readTree(String text) {
        try {
            return text == null ? json.createObjectNode() : json.readTree(text);
        } catch (JsonProcessingException e) {
            return json.createObjectNode();
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
