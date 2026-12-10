package com.intrafleettech.fleet;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * The client's vehicles as they are right now: where each one is, what it is doing and who is driving
 * (progress.md P4-1). The registry view of a vehicle (details, speed limit) stays at {@code /api/v1/vehicles}.
 */
@RestController
@RequestMapping("/api/v1/fleet")
public class FleetController {

    /** The pilot's clients work in Central Africa Time; "today" in the summary is a day there. */
    public static final ZoneId ZONE = ZoneId.of("Africa/Harare");

    private final FleetViews views;

    public FleetController(FleetViews views) {
        this.views = views;
    }

    /**
     * @param status      MOVING, IDLING, PARKED or NO_GPS from the newest record; OFFLINE when the tracker has been
     *                    silent for longer than its limit; NO_DATA when a fitted tracker has not reported yet;
     *                    NO_TRACKER when nothing is fitted
     * @param statusSince when the vehicle entered that status
     * @param fixTime     time of the record that gave lat/lon (the last valid fix); may be older than deviceTime
     * @param deviceTime  time of the newest record
     */
    public record LiveVehicle(long id, String regNo, String name, String make, String model, Integer year,
                              Integer speedLimitKmh, Long deviceId, String deviceModel, String status,
                              OffsetDateTime statusSince, Double lat, Double lon, OffsetDateTime fixTime,
                              OffsetDateTime deviceTime, Double speedKmh, Integer course, Boolean ignition,
                              String driverTag, Long driverId, String driverName) {
    }

    /**
     * @param unacknowledgedEvents events of the last seven days that nobody has acknowledged (OFFLINE included)
     * @param day                  the local day the "today" figures cover
     */
    public record Summary(int vehicles, int withTracker, int moving, int idling, int parked, int offline, int noGps,
                          int noData, long unacknowledgedEvents, long tripsToday, long distanceTodayM,
                          long overspeedToday, LocalDate day, OffsetDateTime generatedAt) {
    }

    @GetMapping("/summary")
    public Summary summary() {
        return views.summary();
    }

    @GetMapping("/vehicles")
    public List<LiveVehicle> vehicles() {
        return views.live();
    }

    @GetMapping("/vehicles/{id}")
    public LiveVehicle vehicle(@PathVariable long id) {
        return views.live(id);
    }

    @Service
    @Transactional(readOnly = true)
    public static class FleetViews {

        // A tracker's live row counts only while it is still stamped with this client and this vehicle: after a
        // tracker moves, the row keeps the previous owner's last position until its next record.
        private static final String LIVE = """
                SELECT v.id, v.reg_no, v.name, v.make, v.model, v.year, v.speed_limit_kmh,
                       d.id AS device_id, d.model AS device_model,
                       CASE WHEN d.id IS NULL THEN 'NO_TRACKER'
                            WHEN l.device_id IS NULL THEN 'NO_DATA'
                            WHEN l.offline_since IS NOT NULL THEN 'OFFLINE'
                            ELSE COALESCE(l.status, 'NO_DATA') END AS status,
                       CASE WHEN l.offline_since IS NOT NULL THEN l.offline_since ELSE l.status_since END AS status_since,
                       l.lat, l.lon, l.fix_time, l.device_time, l.speed_kmh, l.course, l.ignition,
                       l.driver_tag, g.driver_id, r.name AS driver_name
                FROM vehicle v
                LEFT JOIN device d ON d.tenant_id = v.tenant_id AND d.vehicle_id = v.id AND d.status <> 'RETIRED'
                LEFT JOIN device_latest l ON l.device_id = d.id AND l.tenant_id = v.tenant_id AND l.vehicle_id = v.id
                LEFT JOIN driver_tag g ON g.tenant_id = v.tenant_id AND g.tag_id = l.driver_tag
                LEFT JOIN driver r ON r.tenant_id = v.tenant_id AND r.id = g.driver_id
                WHERE v.tenant_id = :t AND v.archived_at IS NULL""";

        private final TenantDb db;

        public FleetViews(TenantDb db) {
            this.db = db;
        }

        public List<LiveVehicle> live() {
            return db.jdbc().sql(LIVE + " ORDER BY v.reg_no").param("t", TenantContext.requireTenantId())
                    .query(LiveVehicle.class).list();
        }

        public LiveVehicle live(long vehicleId) {
            return db.jdbc().sql(LIVE + " AND v.id = :v").param("t", TenantContext.requireTenantId())
                    .param("v", vehicleId).query(LiveVehicle.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Vehicle"));
        }

        public Summary summary() {
            long tenant = TenantContext.requireTenantId();
            List<LiveVehicle> live = live();
            OffsetDateTime now = OffsetDateTime.now(ZONE);
            OffsetDateTime dayStart = now.toLocalDate().atStartOfDay(ZONE).toOffsetDateTime();
            var trips = db.jdbc().sql("""
                            SELECT count(*) AS trips, COALESCE(sum(distance_m), 0) AS distance FROM trip
                            WHERE tenant_id = :t AND start_time >= :from""")
                    .param("t", tenant).param("from", dayStart).query().singleRow();
            long overspeed = db.jdbc().sql("""
                            SELECT count(*) FROM event
                            WHERE tenant_id = :t AND start_time >= :from AND type IN ('OVERSPEED', 'DEVICE_OVERSPEED')
                              AND merged_into IS NULL""")
                    .param("t", tenant).param("from", dayStart).query(Long.class).single();
            long open = db.jdbc().sql("""
                            SELECT count(*) FROM event
                            WHERE tenant_id = :t AND start_time >= :from AND acknowledged_at IS NULL
                              AND merged_into IS NULL""")
                    .param("t", tenant).param("from", now.minusDays(7)).query(Long.class).single();
            return new Summary(live.size(),
                    (int) live.stream().filter(v -> v.deviceId() != null).count(),
                    count(live, "MOVING"), count(live, "IDLING"), count(live, "PARKED"), count(live, "OFFLINE"),
                    count(live, "NO_GPS"), count(live, "NO_DATA"),
                    open, ((Number) trips.get("trips")).longValue(), ((Number) trips.get("distance")).longValue(),
                    overspeed, now.toLocalDate(), now);
        }

        private static int count(List<LiveVehicle> live, String status) {
            return (int) live.stream().filter(v -> status.equals(v.status())).count();
        }
    }
}
