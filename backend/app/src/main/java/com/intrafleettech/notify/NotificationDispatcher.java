package com.intrafleettech.notify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns new events and site visits into alerts (progress.md Phase 8, item 4).
 *
 * <p>Triggers queue every new event and visit in the transaction that stores it. This class takes the queue,
 * reads what each entry points at, and writes one alert if at least one of the client's rules asks for it. It is
 * deliberately outside the processing engine: an alert is news, so it depends on the clock (old records that
 * arrive late are not news) and must never be made twice, while the engine replays the past freely.
 *
 * <p>What keeps an alert from being repeated:
 * <ul>
 *   <li>only a new row is queued; a replay writes existing rows again as updates;</li>
 *   <li>an alert carries the natural key of what happened and that key is unique per client;</li>
 *   <li>a replay can move the start of an overspeed by a record or two, which is a new row: for the kinds where
 *       that happens there is at most one alert per vehicle per quiet period.</li>
 * </ul>
 */
@Service
public class NotificationDispatcher {

    public static final String SITE_ARRIVAL = "SITE_ARRIVAL";
    public static final String SITE_DEPARTURE = "SITE_DEPARTURE";
    public static final String OVERSPEED = "OVERSPEED";
    public static final String HARSH_DRIVING = "HARSH_DRIVING";
    public static final String TRACKER_SILENT = "TRACKER_SILENT";
    public static final String POWER_UNPLUG = "POWER_UNPLUG";
    public static final String DRIVER_TAG = "DRIVER_TAG";
    public static final Set<String> KINDS = Set.of(SITE_ARRIVAL, SITE_DEPARTURE, OVERSPEED, HARSH_DRIVING, TRACKER_SILENT,
            POWER_UNPLUG, DRIVER_TAG);
    public static final Set<String> SITE_KINDS = Set.of(SITE_ARRIVAL, SITE_DEPARTURE);

    /** Kinds of which a replay or a restless driver can produce several in a row. */
    private static final Set<String> QUIETED = Set.of(OVERSPEED, HARSH_DRIVING, DRIVER_TAG);
    /** Widest first. */
    private static final List<String> SHARED = List.of("EVERYONE", "DISPATCH", "ADMINS");

    private final SystemDb db;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final NotifyProperties properties;

    public NotificationDispatcher(SystemDb db, ObjectMapper json, MeterRegistry meters, NotifyProperties properties) {
        this.db = db;
        this.json = json;
        this.meters = meters;
        this.properties = properties;
    }

    private record Queued(long id, long tenantId, String source, long deviceId, String eventType, Long geofenceId,
                          OffsetDateTime at) {
    }

    /** What happened, read from the event or visit the queue entry points at. */
    private record Occurrence(String kind, Long vehicleId, Long geofenceId, Instant occurredAt, boolean ageless,
                              String key, Map<String, Object> data) {
    }

    private record Rule(String audience, Long createdBy) {
    }

    /**
     * Takes up to {@code max} queue entries and writes the alerts they call for, in one transaction: if it fails,
     * the entries are still queued. Entries another instance is working on are skipped, not waited for.
     *
     * @return entries taken
     */
    public int dispatch(int max) {
        Integer taken = db.tx().execute(status -> {
            List<Queued> queue = new ArrayList<>(db.jdbc().sql("""
                            DELETE FROM notify_queue WHERE id IN (
                                SELECT id FROM notify_queue ORDER BY id LIMIT :n FOR UPDATE SKIP LOCKED)
                            RETURNING id, tenant_id, source, device_id, event_type, geofence_id, at""")
                    .param("n", max)
                    .query((rs, n) -> new Queued(rs.getLong("id"), rs.getLong("tenant_id"), rs.getString("source"),
                            rs.getLong("device_id"), rs.getString("event_type"), (Long) rs.getObject("geofence_id"),
                            rs.getObject("at", OffsetDateTime.class)))
                    .list());
            // In the order things were stored: the first of two alike is the one that is told.
            queue.sort(Comparator.comparingLong(Queued::id));
            Instant now = Instant.now();
            int written = 0;
            for (Queued entry : queue) {
                Occurrence occurrence = "EVENT".equals(entry.source()) ? event(entry) : visit(entry);
                if (occurrence != null && tell(entry.tenantId(), entry.deviceId(), occurrence, now)) {
                    written++;
                }
            }
            if (written > 0) {
                meters.counter("ift.notify.alerts").increment(written);
            }
            return queue.size();
        });
        return taken == null ? 0 : taken;
    }

    /** Deletes alerts past their keeping time. Returns how many. */
    public int prune() {
        return db.jdbc().sql("DELETE FROM notification WHERE created_at < now() - make_interval(secs => :s)")
                .param("s", properties.keep().toSeconds()).update();
    }

    public long queued() {
        return db.jdbc().sql("SELECT count(*) FROM notify_queue").query(Long.class).single();
    }

    // ----------------------------------------------------------------------------------------------- reading

    private Occurrence event(Queued entry) {
        return db.jdbc().sql("""
                        SELECT e.id, e.tenant_id, e.vehicle_id, e.type, e.start_time, e.end_time, e.payload::text AS payload,
                               e.merged_into, v.reg_no, v.name AS vehicle_name, d.name AS driver_name
                        FROM event e
                        LEFT JOIN vehicle v ON v.id = e.vehicle_id
                        LEFT JOIN driver d ON d.id = e.driver_id
                        WHERE e.device_id = :d AND e.type = :type AND e.start_time = :at""")
                .param("d", entry.deviceId()).param("type", entry.eventType()).param("at", entry.at())
                .query((rs, n) -> {
                    // Gone again, another client's by now, folded into the server's own overspeed, or a tracker
                    // on no vehicle: nothing to tell.
                    if (rs.getLong("tenant_id") != entry.tenantId() || rs.getObject("vehicle_id") == null
                            || rs.getObject("merged_into") != null) {
                        return null;
                    }
                    String type = rs.getString("type");
                    Instant start = rs.getObject("start_time", OffsetDateTime.class).toInstant();
                    OffsetDateTime endTime = rs.getObject("end_time", OffsetDateTime.class);
                    JsonNode payload = read(rs.getString("payload"));
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("vehicle", rs.getString("reg_no"));
                    put(data, "vehicleName", rs.getString("vehicle_name"));
                    put(data, "driver", rs.getString("driver_name"));
                    data.put("eventId", rs.getLong("id"));
                    data.put("eventType", type);
                    String kind;
                    Instant occurred = start;
                    boolean ageless = false;
                    switch (type) {
                        case "OVERSPEED" -> {
                            kind = OVERSPEED;
                            put(data, "limitKmh", number(payload, "limitKmh"));
                            put(data, "speedKmh", number(payload, "maxSpeedKmh"));
                        }
                        case "DEVICE_OVERSPEED" -> {
                            kind = OVERSPEED;
                            put(data, "speedKmh", number(payload, "startSpeedKmh"));
                        }
                        case "HARSH_ACCELERATION", "HARSH_BRAKING", "HARSH_CORNERING" -> {
                            kind = HARSH_DRIVING;
                            put(data, "speedKmh", number(payload, "speedKmh"));
                        }
                        case "POWER_UNPLUG" -> kind = POWER_UNPLUG;
                        case "OFFLINE" -> {
                            // Raised by the clock some hours after the last record; told unless the tracker is
                            // already back.
                            if (endTime != null) {
                                return null;
                            }
                            kind = TRACKER_SILENT;
                            ageless = true;
                        }
                        case "UNKNOWN_TAG" -> {
                            kind = DRIVER_TAG;
                            put(data, "tag", payload.path("tag").isTextual() ? payload.path("tag").asText() : null);
                        }
                        case "NO_DRIVER_TAG" -> {
                            // Known only when the trip has ended; that is the moment it becomes news.
                            kind = DRIVER_TAG;
                            if (endTime != null) {
                                occurred = endTime.toInstant();
                            }
                            data.put("tripStart", start.toString());
                        }
                        default -> {
                            return null;
                        }
                    }
                    return new Occurrence(kind, rs.getLong("vehicle_id"), null, occurred, ageless,
                            "E:" + entry.deviceId() + ":" + type + ":" + start.toEpochMilli(), data);
                })
                .optional().orElse(null);
    }

    private Occurrence visit(Queued entry) {
        boolean arrival = "ARRIVAL".equals(entry.source());
        return db.jdbc().sql("""
                        SELECT g.tenant_id, g.vehicle_id, g.enter_time, g.exit_time, z.name AS site, z.category,
                               v.reg_no, v.name AS vehicle_name
                        FROM geofence_visit g
                        JOIN geofence z ON z.id = g.geofence_id
                        LEFT JOIN vehicle v ON v.id = g.vehicle_id
                        WHERE g.device_id = :d AND g.geofence_id = :z AND g.enter_time = :at""")
                .param("d", entry.deviceId()).param("z", entry.geofenceId()).param("at", entry.at())
                .query((rs, n) -> {
                    OffsetDateTime exit = rs.getObject("exit_time", OffsetDateTime.class);
                    if (rs.getLong("tenant_id") != entry.tenantId() || rs.getObject("vehicle_id") == null
                            || (!arrival && exit == null)) {
                        return null;
                    }
                    Instant enter = rs.getObject("enter_time", OffsetDateTime.class).toInstant();
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("vehicle", rs.getString("reg_no"));
                    put(data, "vehicleName", rs.getString("vehicle_name"));
                    data.put("site", rs.getString("site"));
                    data.put("siteCategory", rs.getString("category"));
                    if (!arrival) {
                        data.put("staySeconds", Duration.between(enter, exit.toInstant()).toSeconds());
                    }
                    // Keyed by the arrival either way: a replay that moves the departure by a record tells nobody again.
                    return new Occurrence(arrival ? SITE_ARRIVAL : SITE_DEPARTURE, rs.getLong("vehicle_id"),
                            entry.geofenceId(), arrival ? enter : exit.toInstant(), false,
                            (arrival ? "A:" : "D:") + entry.deviceId() + ":" + entry.geofenceId() + ":" + enter.toEpochMilli(),
                            data);
                })
                .optional().orElse(null);
    }

    // ----------------------------------------------------------------------------------------------- telling

    private boolean tell(long tenant, long deviceId, Occurrence o, Instant now) {
        if (!o.ageless() && o.occurredAt().isBefore(now.minus(properties.maxAge()))) {
            return false;
        }
        OffsetDateTime occurred = o.occurredAt().atOffset(ZoneOffset.UTC);
        // A silent tracker's event starts at its last record, which may be before the rule was made; what the rule
        // must predate is the silence being noticed, and that is now.
        List<Rule> rules = db.jdbc().sql("""
                        SELECT r.audience, r.created_by FROM notify_rule r
                        WHERE r.tenant_id = :t AND r.kind = :kind AND r.enabled AND r.active_from <= :when
                          AND (r.vehicle_id IS NULL OR r.vehicle_id = :vehicle)
                          AND (r.geofence_id IS NULL OR r.geofence_id = :site)
                          AND (r.audience <> 'ME' OR EXISTS (
                                SELECT 1 FROM app_user u
                                WHERE u.id = r.created_by AND u.tenant_id = r.tenant_id AND u.status = 'ACTIVE'))""")
                .param("t", tenant).param("kind", o.kind())
                .param("when", o.ageless() ? now.atOffset(ZoneOffset.UTC) : occurred)
                .param("vehicle", o.vehicleId()).param("site", o.geofenceId())
                .query((rs, n) -> new Rule(rs.getString("audience"), (Long) rs.getObject("created_by"))).list();
        if (rules.isEmpty()) {
            return false;
        }
        String audience = SHARED.stream().filter(a -> rules.stream().anyMatch(r -> r.audience().equals(a)))
                .findFirst().orElse("NONE");
        Long[] users = rules.stream().filter(r -> "ME".equals(r.audience())).map(Rule::createdBy).distinct()
                .toArray(Long[]::new);

        if (QUIETED.contains(o.kind()) && !properties.quietPeriod().isZero()) {
            long quiet = properties.quietPeriod().toSeconds();
            boolean recent = db.jdbc().sql("""
                            SELECT EXISTS (SELECT 1 FROM notification
                                           WHERE tenant_id = :t AND kind = :kind AND vehicle_id = :vehicle
                                             AND occurred_at > :at - make_interval(secs => :q)
                                             AND occurred_at < :at + make_interval(secs => :q))""")
                    .param("t", tenant).param("kind", o.kind()).param("vehicle", o.vehicleId()).param("at", occurred)
                    .param("q", quiet).query(Boolean.class).single();
            if (recent) {
                return false;
            }
        }
        return db.jdbc().sql("""
                        INSERT INTO notification (tenant_id, kind, audience, user_ids, vehicle_id, geofence_id, device_id,
                            occurred_at, dedupe_key, data)
                        VALUES (:t, :kind, :audience, :users, :vehicle, :site, :device, :at, :key, CAST(:data AS jsonb))
                        ON CONFLICT (tenant_id, dedupe_key) DO NOTHING""")
                .param("t", tenant).param("kind", o.kind()).param("audience", audience).param("users", users)
                .param("vehicle", o.vehicleId()).param("site", o.geofenceId()).param("device", deviceId)
                .param("at", occurred).param("key", o.key()).param("data", write(o.data()))
                .update() > 0;
    }

    // ----------------------------------------------------------------------------------------------- helpers

    private static void put(Map<String, Object> data, String key, Object value) {
        if (value != null) {
            data.put(key, value);
        }
    }

    private static Double number(JsonNode payload, String field) {
        JsonNode node = payload.path(field);
        return node.isNumber() ? node.asDouble() : null;
    }

    private JsonNode read(String text) {
        try {
            return json.readTree(text == null ? "{}" : text);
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
}
