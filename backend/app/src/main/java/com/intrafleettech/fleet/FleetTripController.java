package com.intrafleettech.fleet;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.geofence.Places;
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

/**
 * Trips across the whole client, and one trip with its path and what happened on it (progress.md P4-1).
 * A vehicle's own trip list stays at {@code /api/v1/vehicles/{vehicleId}/trips}.
 */
@RestController
@RequestMapping("/api/v1/trips")
public class FleetTripController {

    private final FleetTrips trips;

    public FleetTripController(FleetTrips trips) {
        this.trips = trips;
    }

    /**
     * @param status         OPEN while the trip is in progress, CLOSED once ignition went off
     * @param trackerOffline true when the trip is still OPEN but its tracker has gone silent: the trip has not
     *                       been seen to end, and {@code endTime} is the tracker's last record. Show it as
     *                       "last seen at", not as a trip in progress.
     * @param startPlace     the client's site the trip started at, null when it started at none; likewise endPlace
     */
    public record FleetTrip(long id, long vehicleId, String regNo, String vehicleName, long deviceId, String driverTag,
                            Long driverId, String driverName, OffsetDateTime startTime, OffsetDateTime endTime,
                            Double startLat, Double startLon, Double endLat, Double endLon, int distanceM,
                            String distanceSource, double maxSpeedKmh, int idleS, String status,
                            boolean trackerOffline, String startPlace, String endPlace) {

        FleetTrip named(Places.Resolver places) {
            return new FleetTrip(id, vehicleId, regNo, vehicleName, deviceId, driverTag, driverId, driverName, startTime,
                    endTime, startLat, startLon, endLat, endLon, distanceM, distanceSource, maxSpeedKmh, idleS, status,
                    trackerOffline, places.at(startLat, startLon), places.at(endLat, endLon));
        }
    }

    public record TripDetail(FleetTrip trip, PositionController.Path path, List<EventController.Event> events) {
    }

    /** Trips that started in [from, to), newest first. Defaults to the last seven days. */
    @GetMapping
    public List<FleetTrip> list(@RequestParam(required = false) Long vehicleId,
                                @RequestParam(required = false) Long driverId,
                                @RequestParam(required = false) Instant from,
                                @RequestParam(required = false) Instant to,
                                @RequestParam(defaultValue = "200") int limit) {
        Instant end = to == null ? Instant.now().plus(1, ChronoUnit.DAYS) : to;
        Instant start = from == null ? end.minus(8, ChronoUnit.DAYS) : from;
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("from must be before to");
        }
        return trips.list(vehicleId, driverId, start, end, Math.max(1, Math.min(limit, 2_000)));
    }

    /** One trip, the fixes recorded during it and the events that started during it. */
    @GetMapping("/{id}")
    public TripDetail get(@PathVariable long id,
                          @RequestParam(defaultValue = "" + PositionController.DEFAULT_POINTS) int maxPoints) {
        return trips.detail(id, maxPoints);
    }

    @Service
    @Transactional(readOnly = true)
    public static class FleetTrips {

        private static final String SELECT = """
                SELECT t.id, t.vehicle_id, v.reg_no, v.name AS vehicle_name, t.device_id, t.driver_tag, t.driver_id,
                       d.name AS driver_name, t.start_time, t.end_time, t.start_lat, t.start_lon, t.end_lat, t.end_lon,
                       t.distance_m, t.distance_source, t.max_speed_kmh, t.idle_s, t.status,
                       (t.status = 'OPEN' AND l.offline_since IS NOT NULL) AS tracker_offline,
                       NULL::text AS start_place, NULL::text AS end_place
                FROM trip t
                JOIN vehicle v ON v.tenant_id = t.tenant_id AND v.id = t.vehicle_id
                LEFT JOIN driver d ON d.tenant_id = t.tenant_id AND d.id = t.driver_id
                LEFT JOIN device_latest l ON l.device_id = t.device_id AND l.tenant_id = t.tenant_id
                WHERE t.tenant_id = :t""";

        private final TenantDb db;
        private final PositionController.Paths paths;
        private final EventController.Events events;
        private final Places places;

        public FleetTrips(TenantDb db, PositionController.Paths paths, EventController.Events events, Places places) {
            this.db = db;
            this.paths = paths;
            this.events = events;
            this.places = places;
        }

        public List<FleetTrip> list(Long vehicleId, Long driverId, Instant from, Instant to, int limit) {
            StringBuilder sql = new StringBuilder(SELECT).append(" AND t.start_time >= :from AND t.start_time < :to");
            if (vehicleId != null) {
                sql.append(" AND t.vehicle_id = :vehicle");
            }
            if (driverId != null) {
                sql.append(" AND t.driver_id = :driver");
            }
            sql.append(" ORDER BY t.start_time DESC, t.id DESC LIMIT :limit");
            var statement = db.jdbc().sql(sql.toString()).param("t", TenantContext.requireTenantId())
                    .param("from", from.atOffset(ZoneOffset.UTC)).param("to", to.atOffset(ZoneOffset.UTC))
                    .param("limit", limit);
            if (vehicleId != null) {
                statement = statement.param("vehicle", vehicleId);
            }
            if (driverId != null) {
                statement = statement.param("driver", driverId);
            }
            List<FleetTrip> trips = statement.query(FleetTrip.class).list();
            Places.Resolver sites = places.current();
            return sites.isEmpty() ? trips : trips.stream().map(trip -> trip.named(sites)).toList();
        }

        public TripDetail detail(long id, int maxPoints) {
            FleetTrip trip = db.jdbc().sql(SELECT + " AND t.id = :id").param("t", TenantContext.requireTenantId())
                    .param("id", id).query(FleetTrip.class).optional().orElseThrow(() -> ApiException.notFound("Trip"))
                    .named(places.current());
            Instant start = trip.startTime().toInstant();
            Instant end = trip.endTime().toInstant();
            PositionController.Path path = paths.read(trip.vehicleId(), trip.deviceId(), start, end, maxPoints);
            // Events are listed by their start in [from, to): one millisecond past the end takes in the last record.
            List<EventController.Event> during = events.list(null, trip.vehicleId(), start, end.plusMillis(1), false, false, 500);
            return new TripDetail(trip, path, during);
        }
    }
}
