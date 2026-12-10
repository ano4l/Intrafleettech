package com.intrafleettech.fleet;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Where a vehicle has been: its valid fixes over a period, thinned for long periods (progress.md P4-1). */
@RestController
@RequestMapping("/api/v1/vehicles/{vehicleId}/positions")
public class PositionController {

    static final int DEFAULT_POINTS = 2_000;
    static final int MAX_POINTS = 5_000;
    static final Duration MAX_RANGE = Duration.ofDays(31);

    private final Paths paths;

    public PositionController(Paths paths) {
        this.paths = paths;
    }

    public record Point(OffsetDateTime time, double lat, double lon, double speedKmh, Integer course, Boolean ignition) {
    }

    /**
     * @param bucketSeconds 0 when every fix is returned; otherwise the first fix of each period of this length
     * @param total         valid fixes in the period before thinning
     */
    public record Path(OffsetDateTime from, OffsetDateTime to, int bucketSeconds, long total, List<Point> points) {
    }

    /** Fixes in [from, to], oldest first. Defaults to the last 24 hours; at most 31 days. */
    @GetMapping
    public Path list(@PathVariable long vehicleId,
                     @RequestParam(required = false) Instant from,
                     @RequestParam(required = false) Instant to,
                     @RequestParam(defaultValue = "" + DEFAULT_POINTS) int maxPoints) {
        Instant end = to == null ? Instant.now() : to;
        Instant start = from == null ? end.minus(24, ChronoUnit.HOURS) : from;
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("from must be before to");
        }
        if (Duration.between(start, end).compareTo(MAX_RANGE) > 0) {
            throw ApiException.badRequest("At most 31 days at a time");
        }
        return paths.ofVehicle(vehicleId, start, end, maxPoints);
    }

    @Service
    @Transactional(readOnly = true)
    public static class Paths {

        private static final String WHERE = " " + """
                 FROM position_tenant
                 WHERE vehicle_id = :v AND device_time >= :from AND device_time <= :to
                   AND fix_valid AND lat IS NOT NULL AND lon IS NOT NULL""";

        private final TenantDb db;

        public Paths(TenantDb db) {
            this.db = db;
        }

        public Path ofVehicle(long vehicleId, Instant from, Instant to, int maxPoints) {
            boolean exists = db.jdbc().sql("SELECT EXISTS (SELECT 1 FROM vehicle WHERE tenant_id = :t AND id = :v)")
                    .param("t", TenantContext.requireTenantId()).param("v", vehicleId).query(Boolean.class).single();
            if (!exists) {
                throw ApiException.notFound("Vehicle");
            }
            return read(vehicleId, null, from, to, maxPoints);
        }

        /**
         * The fixes of a vehicle (and, when given, of one tracker on it) in [from, to]. {@code position_tenant}
         * shows only the current client's rows, so a vehicle of another client yields nothing.
         */
        public Path read(long vehicleId, Long deviceId, Instant from, Instant to, int maxPoints) {
            int cap = Math.max(2, Math.min(maxPoints, MAX_POINTS));
            String where = WHERE + (deviceId == null ? "" : " AND device_id = :d");
            OffsetDateTime start = from.atOffset(ZoneOffset.UTC);
            OffsetDateTime end = to.atOffset(ZoneOffset.UTC);
            var count = db.jdbc().sql("SELECT count(*)" + where).param("v", vehicleId).param("from", start).param("to", end);
            long total = (deviceId == null ? count : count.param("d", deviceId)).query(Long.class).single();
            int bucket = 0;
            String sql;
            if (total <= cap) {
                sql = "SELECT device_time AS time, lat, lon, speed_kmh, course, ignition" + where + " ORDER BY device_time";
            } else {
                // One fix per period keeps the shape of the path; the period is sized so the cap is met.
                bucket = (int) Math.max(1, Math.ceil(Duration.between(from, to).toSeconds() / (double) cap));
                sql = """
                        SELECT time, lat, lon, speed_kmh, course, ignition FROM (
                            SELECT DISTINCT ON (bucket) bucket, device_time AS time, lat, lon, speed_kmh, course, ignition
                            FROM (SELECT time_bucket(:bucket * interval '1 second', device_time) AS bucket,
                                         device_time, lat, lon, speed_kmh, course, ignition""" + where + """
                            ) fixes ORDER BY bucket, device_time
                        ) thinned ORDER BY time""";
            }
            var query = db.jdbc().sql(sql).param("v", vehicleId).param("from", start).param("to", end);
            if (deviceId != null) {
                query = query.param("d", deviceId);
            }
            if (bucket > 0) {
                query = query.param("bucket", bucket);
            }
            return new Path(start, end, bucket, total, query.query(Point.class).list());
        }
    }
}
