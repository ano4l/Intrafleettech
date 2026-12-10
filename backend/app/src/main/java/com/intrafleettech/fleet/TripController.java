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

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** A vehicle's trips, as derived by the processing engine (progress.md Phase 3). */
@RestController
@RequestMapping("/api/v1/vehicles/{vehicleId}/trips")
public class TripController {

    private final Trips trips;

    public TripController(Trips trips) {
        this.trips = trips;
    }

    /**
     * @param status         OPEN while the trip is in progress, CLOSED once ignition went off
     * @param distanceSource CAN (engine mileage), ODOMETER (the tracker's GPS odometer) or GPS (between fixes)
     * @param idleS          seconds standing still with ignition on
     */
    public record Trip(long id, long vehicleId, long deviceId, String driverTag, Long driverId, String driverName,
                       OffsetDateTime startTime, OffsetDateTime endTime, Double startLat, Double startLon,
                       Double endLat, Double endLon, int distanceM, String distanceSource, double maxSpeedKmh,
                       int idleS, String status) {
    }

    /** Trips that started in [from, to), newest first. Defaults to the last seven days. */
    @GetMapping
    public List<Trip> list(@PathVariable long vehicleId,
                           @RequestParam(required = false) Instant from,
                           @RequestParam(required = false) Instant to,
                           @RequestParam(defaultValue = "500") int limit) {
        Instant end = to == null ? Instant.now().plus(1, ChronoUnit.DAYS) : to;
        Instant start = from == null ? end.minus(8, ChronoUnit.DAYS) : from;
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("from must be before to");
        }
        return trips.list(vehicleId, start, end, Math.max(1, Math.min(limit, 2_000)));
    }

    @Service
    @Transactional(readOnly = true)
    public static class Trips {

        private final TenantDb db;

        public Trips(TenantDb db) {
            this.db = db;
        }

        public List<Trip> list(long vehicleId, Instant from, Instant to, int limit) {
            long tenant = TenantContext.requireTenantId();
            boolean exists = db.jdbc().sql("SELECT EXISTS (SELECT 1 FROM vehicle WHERE tenant_id = :t AND id = :v)")
                    .param("t", tenant).param("v", vehicleId).query(Boolean.class).single();
            if (!exists) {
                throw ApiException.notFound("Vehicle");
            }
            return db.jdbc().sql("""
                            SELECT t.id, t.vehicle_id, t.device_id, t.driver_tag, t.driver_id, d.name AS driver_name,
                                   t.start_time, t.end_time, t.start_lat, t.start_lon, t.end_lat, t.end_lon,
                                   t.distance_m, t.distance_source, t.max_speed_kmh, t.idle_s, t.status
                            FROM trip t LEFT JOIN driver d ON d.tenant_id = t.tenant_id AND d.id = t.driver_id
                            WHERE t.tenant_id = :t AND t.vehicle_id = :v AND t.start_time >= :from AND t.start_time < :to
                            ORDER BY t.start_time DESC LIMIT :limit""")
                    .param("t", tenant).param("v", vehicleId)
                    .param("from", from.atOffset(ZoneOffset.UTC)).param("to", to.atOffset(ZoneOffset.UTC))
                    .param("limit", limit)
                    .query(Trip.class).list();
        }
    }
}
