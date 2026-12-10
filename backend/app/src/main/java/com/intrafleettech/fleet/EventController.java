package com.intrafleettech.fleet;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.intrafleettech.api.ApiException;
import com.intrafleettech.auth.CurrentUser;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

/**
 * Events raised by the processing engine (progress.md P3-7): overspeed, harsh driving, driver-tag problems, power
 * unplugged, tracker offline. A tracker-reported overspeed that describes the same episode as a server-detected
 * one is folded into it and left out of the list unless asked for.
 */
@RestController
@RequestMapping("/api/v1/events")
public class EventController {

    public static final Set<String> TYPES = Set.of("OVERSPEED", "DEVICE_OVERSPEED", "HARSH_ACCELERATION",
            "HARSH_BRAKING", "HARSH_CORNERING", "UNKNOWN_TAG", "NO_DRIVER_TAG", "POWER_UNPLUG", "OFFLINE");

    private final Events events;

    public EventController(Events events) {
        this.events = events;
    }

    /**
     * @param endTime null while the condition lasts
     * @param payload details that depend on the type (limit and maximum speed, tag, harsh value)
     */
    public record Event(long id, String type, Long vehicleId, long deviceId, String driverTag, Long driverId,
                        String driverName, OffsetDateTime startTime, OffsetDateTime endTime, Double lat, Double lon,
                        @JsonRawValue String payload, OffsetDateTime mergedInto, Long acknowledgedBy,
                        OffsetDateTime acknowledgedAt) {
    }

    /** Events that started in [from, to), newest first. Defaults to the last seven days. */
    @GetMapping
    public List<Event> list(@RequestParam(required = false) String type,
                            @RequestParam(required = false) Long vehicleId,
                            @RequestParam(required = false) Instant from,
                            @RequestParam(required = false) Instant to,
                            @RequestParam(defaultValue = "false") boolean unacknowledged,
                            @RequestParam(defaultValue = "false") boolean includeMerged,
                            @RequestParam(defaultValue = "500") int limit) {
        if (type != null && !TYPES.contains(type)) {
            throw ApiException.badRequest("Unknown event type");
        }
        Instant end = to == null ? Instant.now().plus(1, ChronoUnit.DAYS) : to;
        Instant start = from == null ? end.minus(8, ChronoUnit.DAYS) : from;
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("from must be before to");
        }
        return events.list(type, vehicleId, start, end, unacknowledged, includeMerged, Math.max(1, Math.min(limit, 2_000)));
    }

    @GetMapping("/{id}")
    public Event get(@PathVariable long id) {
        return events.get(id);
    }

    /** Records who dealt with the event and when. Acknowledging again changes nothing. */
    @PostMapping("/{id}/acknowledge")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Event acknowledge(@PathVariable long id) {
        return events.acknowledge(id, CurrentUser.get().userId());
    }

    @Service
    @Transactional
    public static class Events {

        private static final String SELECT = """
                SELECT e.id, e.type, e.vehicle_id, e.device_id, e.driver_tag, e.driver_id, d.name AS driver_name,
                       e.start_time, e.end_time, e.lat, e.lon, e.payload::text AS payload, e.merged_into,
                       e.acknowledged_by, e.acknowledged_at
                FROM event e LEFT JOIN driver d ON d.tenant_id = e.tenant_id AND d.id = e.driver_id
                WHERE e.tenant_id = :t""";

        private final TenantDb db;

        public Events(TenantDb db) {
            this.db = db;
        }

        @Transactional(readOnly = true)
        public List<Event> list(String type, Long vehicleId, Instant from, Instant to, boolean unacknowledged,
                                boolean includeMerged, int limit) {
            StringBuilder sql = new StringBuilder(SELECT).append(" AND e.start_time >= :from AND e.start_time < :to");
            if (type != null) {
                sql.append(" AND e.type = :type");
            }
            if (vehicleId != null) {
                sql.append(" AND e.vehicle_id = :vehicle");
            }
            if (unacknowledged) {
                sql.append(" AND e.acknowledged_at IS NULL");
            }
            if (!includeMerged) {
                sql.append(" AND e.merged_into IS NULL");
            }
            sql.append(" ORDER BY e.start_time DESC, e.id DESC LIMIT :limit");
            var statement = db.jdbc().sql(sql.toString())
                    .param("t", TenantContext.requireTenantId())
                    .param("from", from.atOffset(ZoneOffset.UTC)).param("to", to.atOffset(ZoneOffset.UTC))
                    .param("limit", limit);
            if (type != null) {
                statement = statement.param("type", type);
            }
            if (vehicleId != null) {
                statement = statement.param("vehicle", vehicleId);
            }
            return statement.query(Event.class).list();
        }

        @Transactional(readOnly = true)
        public Event get(long id) {
            return db.jdbc().sql(SELECT + " AND e.id = :id")
                    .param("t", TenantContext.requireTenantId()).param("id", id)
                    .query(Event.class).optional().orElseThrow(() -> ApiException.notFound("Event"));
        }

        public Event acknowledge(long id, long userId) {
            db.jdbc().sql("""
                            UPDATE event SET acknowledged_by = :user, acknowledged_at = now()
                            WHERE tenant_id = :t AND id = :id AND acknowledged_at IS NULL""")
                    .param("user", userId).param("t", TenantContext.requireTenantId()).param("id", id).update();
            return get(id);
        }
    }
}
