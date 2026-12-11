package com.intrafleettech.geofence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.api.ApiException;
import com.intrafleettech.auth.CurrentUser;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.processing.DeviceProcessor;
import com.intrafleettech.processing.ProcessingScheduler;
import com.intrafleettech.processing.Zone;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The current client's sites (geofences) and the visits vehicles make to them (progress.md Phase 8, item 4).
 *
 * <p>Visits are derived by the processing engine from positions, like trips. A new site therefore counts from the
 * moment it is made, unless {@code applyFrom} asks for earlier positions to be gone through again; changing a
 * site's shape goes through the positions since the site began again; removing a site keeps its past visits.
 */
@RestController
@RequestMapping("/api/v1/geofences")
public class GeofenceController {

    public static final Set<String> CATEGORIES = Set.of("DEPOT", "CUSTOMER", "FUEL", "BORDER", "RESTRICTED", "OTHER");
    static final int MAX_SITES = 200;
    static final int MIN_RADIUS_M = 25;
    static final int MAX_RADIUS_M = 100_000;
    /** A polygon wider than this is not a site, and the flat-ground geometry would no longer hold. */
    static final double MAX_SPAN_DEG = 2.0;
    static final int MAX_BACKDATE_DAYS = 366;

    /**
     * @param points    polygon corners as [lat, lon] pairs; null for a circle
     * @param insideNow vehicles at the site at the moment
     */
    public record Geofence(long id, String name, String category, String shape, Double centerLat, Double centerLon,
                           Integer radiusM, List<List<Double>> points, OffsetDateTime activeFrom,
                           OffsetDateTime createdAt, int insideNow) {
    }

    /**
     * @param applyFrom on creation only: also find visits in positions stored since this time (at most a year
     *                  back). Without it the site counts from now.
     */
    public record GeofenceRequest(
            @NotBlank @Size(max = 80) String name,
            String category,
            @NotBlank String shape,
            Double centerLat,
            Double centerLon,
            Integer radiusM,
            List<List<Double>> points,
            Instant applyFrom
    ) {
    }

    /** @param removed the site has since been removed */
    public record Visit(long id, long geofenceId, String geofenceName, String category, boolean removed, Long vehicleId,
                        String regNo, String vehicleName, OffsetDateTime enterTime, OffsetDateTime exitTime) {
    }

    private final Geofences geofences;
    private final SystemDb systemDb;
    private final DeviceProcessor processor;
    private final ApplicationEventPublisher events;

    public GeofenceController(Geofences geofences, SystemDb systemDb, DeviceProcessor processor,
                              ApplicationEventPublisher events) {
        this.geofences = geofences;
        this.systemDb = systemDb;
        this.processor = processor;
        this.events = events;
    }

    @GetMapping
    public List<Geofence> list() {
        return geofences.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Geofence create(@Valid @RequestBody GeofenceRequest request) {
        Geofence created = geofences.create(request);
        if (request.applyFrom() != null) {
            reprocess(created.activeFrom().toInstant());
        }
        return created;
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Geofence update(@PathVariable long id, @Valid @RequestBody GeofenceRequest request) {
        Geofences.Updated updated = geofences.update(id, request);
        if (updated.shapeChanged()) {
            reprocess(updated.geofence().activeFrom().toInstant());
        }
        return updated.geofence();
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public void remove(@PathVariable long id) {
        geofences.remove(id);
    }

    /**
     * Visits that began in [from, to), newest first; with {@code open} the vehicles at a site right now, whenever
     * they arrived. Defaults to the last seven days.
     */
    @GetMapping("/visits")
    public List<Visit> visits(@RequestParam(required = false) Long geofenceId,
                              @RequestParam(required = false) Long vehicleId,
                              @RequestParam(required = false) Instant from,
                              @RequestParam(required = false) Instant to,
                              @RequestParam(defaultValue = "false") boolean open,
                              @RequestParam(defaultValue = "200") int limit) {
        Instant end = to == null ? Instant.now().plus(1, ChronoUnit.DAYS) : to;
        Instant start = from == null ? end.minus(8, ChronoUnit.DAYS) : from;
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("from must be before to");
        }
        return geofences.visits(geofenceId, vehicleId, start, end, open, Math.max(1, Math.min(limit, 2_000)));
    }

    /**
     * Asks for the client's trackers to be derived again from {@code from}. After the site is stored: a request
     * that turns out to be unnecessary costs a replay, a missing one would leave visits wrong.
     */
    private void reprocess(Instant from) {
        long tenant = TenantContext.requireTenantId();
        List<Long> devices = systemDb.jdbc().sql("SELECT id FROM device WHERE tenant_id = :t").param("t", tenant)
                .query(Long.class).list();
        devices.forEach(device -> processor.request(device, from, "site"));
        devices.forEach(device -> events.publishEvent(new ProcessingScheduler.Wake(device)));
    }

    @Service
    @Transactional
    public static class Geofences {

        public record Updated(Geofence geofence, boolean shapeChanged) {
        }

        /** A request's shape, checked. */
        private record Shape(String kind, Double lat, Double lon, Integer radiusM, List<List<Double>> points, Zone zone) {
        }

        private static final String SELECT = """
                SELECT g.id, g.name, g.category, g.shape, g.center_lat, g.center_lon, g.radius_m, g.points::text AS points,
                       g.active_from, g.created_at,
                       (SELECT count(*) FROM geofence_visit v
                        WHERE v.tenant_id = g.tenant_id AND v.geofence_id = g.id AND v.exit_time IS NULL) AS inside_now
                FROM geofence g WHERE g.tenant_id = :t AND g.active_until IS NULL""";

        private final TenantDb db;
        private final ObjectMapper json;

        public Geofences(TenantDb db, ObjectMapper json) {
            this.db = db;
            this.json = json;
        }

        @Transactional(readOnly = true)
        public List<Geofence> list() {
            return db.jdbc().sql(SELECT + " ORDER BY lower(g.name)").param("t", TenantContext.requireTenantId())
                    .query(this::row).list();
        }

        @Transactional(readOnly = true)
        public Geofence get(long id) {
            return db.jdbc().sql(SELECT + " AND g.id = :id").param("t", TenantContext.requireTenantId()).param("id", id)
                    .query(this::row).optional().orElseThrow(() -> ApiException.notFound("Site"));
        }

        public Geofence create(GeofenceRequest request) {
            long tenant = TenantContext.requireTenantId();
            Shape shape = shape(request);
            String category = category(request.category());
            Instant from = request.applyFrom();
            if (from != null) {
                Instant now = Instant.now();
                if (from.isAfter(now)) {
                    throw ApiException.badRequest("applyFrom cannot be in the future");
                }
                if (from.isBefore(now.minus(MAX_BACKDATE_DAYS, ChronoUnit.DAYS))) {
                    throw ApiException.badRequest("applyFrom can be at most " + MAX_BACKDATE_DAYS + " days back");
                }
            }
            long live = db.jdbc().sql("SELECT count(*) FROM geofence WHERE tenant_id = :t AND active_until IS NULL")
                    .param("t", tenant).query(Long.class).single();
            if (live >= MAX_SITES) {
                throw ApiException.conflict("A client can have at most " + MAX_SITES + " sites");
            }
            try {
                long id = db.jdbc().sql("""
                                INSERT INTO geofence (tenant_id, name, category, shape, center_lat, center_lon, radius_m,
                                    points, min_lat, max_lat, min_lon, max_lon, active_from, created_by)
                                VALUES (:t, :name, :category, :shape, :lat, :lon, :radius, CAST(:points AS jsonb), :minLat,
                                    :maxLat, :minLon, :maxLon, COALESCE(:from, now()), :user)
                                RETURNING id""")
                        .param("t", tenant).param("name", request.name().trim()).param("category", category)
                        .param("shape", shape.kind()).param("lat", shape.lat()).param("lon", shape.lon())
                        .param("radius", shape.radiusM()).param("points", write(shape.points()))
                        .param("minLat", shape.zone().minLat()).param("maxLat", shape.zone().maxLat())
                        .param("minLon", shape.zone().minLon()).param("maxLon", shape.zone().maxLon())
                        .param("from", from == null ? null : from.atOffset(ZoneOffset.UTC))
                        .param("user", CurrentUser.get().userId())
                        .query(Long.class).single();
                return get(id);
            } catch (DuplicateKeyException e) {
                throw ApiException.conflict("A site with this name already exists");
            }
        }

        public Updated update(long id, GeofenceRequest request) {
            long tenant = TenantContext.requireTenantId();
            Shape shape = shape(request);
            String category = category(request.category());
            // Locked, so two changes of one site are applied one after the other.
            db.jdbc().sql("SELECT id FROM geofence WHERE tenant_id = :t AND id = :id AND active_until IS NULL FOR UPDATE")
                    .param("t", tenant).param("id", id).query(Long.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Site"));
            Geofence before = get(id);
            boolean shapeChanged = !before.shape().equals(shape.kind())
                    || !java.util.Objects.equals(before.centerLat(), shape.lat())
                    || !java.util.Objects.equals(before.centerLon(), shape.lon())
                    || !java.util.Objects.equals(before.radiusM(), shape.radiusM())
                    || !java.util.Objects.equals(before.points(), shape.points());
            try {
                db.jdbc().sql("""
                                UPDATE geofence SET name = :name, category = :category, shape = :shape, center_lat = :lat,
                                    center_lon = :lon, radius_m = :radius, points = CAST(:points AS jsonb), min_lat = :minLat,
                                    max_lat = :maxLat, min_lon = :minLon, max_lon = :maxLon, updated_at = now()
                                WHERE tenant_id = :t AND id = :id""")
                        .param("t", tenant).param("id", id).param("name", request.name().trim())
                        .param("category", category).param("shape", shape.kind()).param("lat", shape.lat())
                        .param("lon", shape.lon()).param("radius", shape.radiusM()).param("points", write(shape.points()))
                        .param("minLat", shape.zone().minLat()).param("maxLat", shape.zone().maxLat())
                        .param("minLon", shape.zone().minLon()).param("maxLon", shape.zone().maxLon())
                        .update();
            } catch (DuplicateKeyException e) {
                throw ApiException.conflict("A site with this name already exists");
            }
            return new Updated(get(id), shapeChanged);
        }

        public void remove(long id) {
            int removed = db.jdbc().sql("""
                            UPDATE geofence SET active_until = GREATEST(now(), active_from), updated_at = now()
                            WHERE tenant_id = :t AND id = :id AND active_until IS NULL""")
                    .param("t", TenantContext.requireTenantId()).param("id", id).update();
            if (removed == 0) {
                throw ApiException.notFound("Site");
            }
        }

        @Transactional(readOnly = true)
        public List<Visit> visits(Long geofenceId, Long vehicleId, Instant from, Instant to, boolean open, int limit) {
            StringBuilder sql = new StringBuilder("""
                    SELECT gv.id, gv.geofence_id, g.name AS geofence_name, g.category,
                           (g.active_until IS NOT NULL) AS removed, gv.vehicle_id, v.reg_no, v.name AS vehicle_name,
                           gv.enter_time, gv.exit_time
                    FROM geofence_visit gv
                    JOIN geofence g ON g.tenant_id = gv.tenant_id AND g.id = gv.geofence_id
                    LEFT JOIN vehicle v ON v.tenant_id = gv.tenant_id AND v.id = gv.vehicle_id
                    WHERE gv.tenant_id = :t""");
            sql.append(open ? " AND gv.exit_time IS NULL AND g.active_until IS NULL"
                    : " AND gv.enter_time >= :from AND gv.enter_time < :to");
            if (geofenceId != null) {
                sql.append(" AND gv.geofence_id = :site");
            }
            if (vehicleId != null) {
                sql.append(" AND gv.vehicle_id = :vehicle");
            }
            sql.append(" ORDER BY gv.enter_time DESC, gv.id DESC LIMIT :limit");
            var statement = db.jdbc().sql(sql.toString()).param("t", TenantContext.requireTenantId()).param("limit", limit);
            if (!open) {
                statement = statement.param("from", from.atOffset(ZoneOffset.UTC)).param("to", to.atOffset(ZoneOffset.UTC));
            }
            if (geofenceId != null) {
                statement = statement.param("site", geofenceId);
            }
            if (vehicleId != null) {
                statement = statement.param("vehicle", vehicleId);
            }
            return statement.query(Visit.class).list();
        }

        // ------------------------------------------------------------------------------------------ helpers

        private Geofence row(ResultSet rs, int n) throws SQLException {
            String points = rs.getString("points");
            return new Geofence(rs.getLong("id"), rs.getString("name"), rs.getString("category"), rs.getString("shape"),
                    (Double) rs.getObject("center_lat"), (Double) rs.getObject("center_lon"),
                    (Integer) rs.getObject("radius_m"), points == null ? null : corners(points),
                    rs.getObject("active_from", OffsetDateTime.class), rs.getObject("created_at", OffsetDateTime.class),
                    rs.getInt("inside_now"));
        }

        private List<List<Double>> corners(String text) {
            try {
                List<List<Double>> corners = new ArrayList<>();
                for (JsonNode corner : json.readTree(text)) {
                    corners.add(List.of(corner.get(0).asDouble(), corner.get(1).asDouble()));
                }
                return corners;
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Stored site corners cannot be read", e);
            }
        }

        private String write(List<List<Double>> points) {
            try {
                return points == null ? null : json.writeValueAsString(points);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }

        private static String category(String category) {
            if (category == null || category.isBlank()) {
                return "OTHER";
            }
            String value = category.trim().toUpperCase();
            if (!CATEGORIES.contains(value)) {
                throw ApiException.badRequest("category must be one of " + String.join(", ", new java.util.TreeSet<>(CATEGORIES)));
            }
            return value;
        }

        private static Shape shape(GeofenceRequest request) {
            String kind = request.shape().trim().toUpperCase();
            if ("CIRCLE".equals(kind)) {
                if (request.centerLat() == null || request.centerLon() == null || request.radiusM() == null) {
                    throw ApiException.badRequest("A circle needs centerLat, centerLon and radiusM");
                }
                coordinate(request.centerLat(), request.centerLon());
                if (request.radiusM() < MIN_RADIUS_M || request.radiusM() > MAX_RADIUS_M) {
                    throw ApiException.badRequest("radiusM must be between " + MIN_RADIUS_M + " and " + MAX_RADIUS_M);
                }
                return new Shape(kind, request.centerLat(), request.centerLon(), request.radiusM(), null,
                        Zone.circle(0, request.centerLat(), request.centerLon(), request.radiusM(), 0, null));
            }
            if (!"POLYGON".equals(kind)) {
                throw ApiException.badRequest("shape must be CIRCLE or POLYGON");
            }
            List<List<Double>> points = request.points();
            if (points == null || points.size() < Zone.MIN_CORNERS || points.size() > Zone.MAX_CORNERS) {
                throw ApiException.badRequest("A polygon needs " + Zone.MIN_CORNERS + " to " + Zone.MAX_CORNERS + " corners");
            }
            double[] ring = new double[points.size() * 2];
            List<List<Double>> clean = new ArrayList<>();
            for (int i = 0; i < points.size(); i++) {
                List<Double> corner = points.get(i);
                if (corner == null || corner.size() != 2 || corner.get(0) == null || corner.get(1) == null) {
                    throw ApiException.badRequest("Each corner is a [lat, lon] pair");
                }
                coordinate(corner.get(0), corner.get(1));
                ring[2 * i] = corner.get(0);
                ring[2 * i + 1] = corner.get(1);
                clean.add(List.of(corner.get(0), corner.get(1)));
            }
            Zone zone = Zone.polygon(0, ring, 0, null);
            if (zone.maxLat() - zone.minLat() > MAX_SPAN_DEG || zone.maxLon() - zone.minLon() > MAX_SPAN_DEG) {
                throw ApiException.badRequest("The polygon is too large to be a site");
            }
            if (zone.areaM2() < 100) {
                throw ApiException.badRequest("The polygon encloses no area: check the order of its corners");
            }
            return new Shape(kind, null, null, null, clean, zone);
        }

        private static void coordinate(double lat, double lon) {
            if (!(lat >= -90 && lat <= 90) || !(lon >= -180 && lon <= 180)) {
                throw ApiException.badRequest("Coordinates are out of range");
            }
        }
    }
}
