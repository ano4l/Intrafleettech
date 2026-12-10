package com.intrafleettech.platform;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * What Intrafleettech staff need to set a client up from the screens (progress.md P4-6): the client's users and
 * vehicles, and what a tracker has been sending. Runs on the system connection, like the rest of
 * {@code /api/v1/platform}, because staff belong to no client.
 */
@RestController
@RequestMapping("/api/v1/platform")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class PlatformSetupController {

    private final SystemDb db;

    public PlatformSetupController(SystemDb db) {
        this.db = db;
    }

    public record ClientUser(long id, String email, String displayName, String role, String status,
                             OffsetDateTime lastLoginAt, OffsetDateTime createdAt) {
    }

    /** @param deviceId the tracker fitted to the vehicle, if any */
    public record ClientVehicle(long id, String regNo, String name, String make, String model, Integer year,
                                Integer speedLimitKmh, Long deviceId, OffsetDateTime archivedAt) {
    }

    public record ClientVehicleRequest(
            @NotBlank @Size(max = 20) String regNo,
            @Size(max = 100) String name,
            @Size(max = 60) String make,
            @Size(max = 60) String model,
            @Min(1950) @Max(2100) Integer year,
            @Min(10) @Max(200) Integer speedLimitKmh
    ) {
    }

    /** @param sampleValue the newest value seen for the reading, as JSON */
    public record ReadingSeen(String key, OffsetDateTime firstSeen, OffsetDateTime lastSeen,
                              @JsonRawValue String sampleValue) {
    }

    /**
     * @param lastSeen       time of the tracker's newest record (its own clock)
     * @param lastReceivedAt when the server last received anything from it
     * @param offlineSince   set while the tracker has been silent for longer than its limit
     * @param gsmSignal      0 to 5, as the tracker reports it
     * @param readings       the newest record's readings, as JSON
     * @param positions24h   records stored in the last 24 hours
     * @param quarantined    records from this IMEI that were refused (unknown tracker, dated ahead and so on)
     */
    public record Diagnostics(long deviceId, String imei, String model, String status, long tenantId, String tenantName,
                              Long vehicleId, String regNo, OffsetDateTime lastSeen, OffsetDateTime lastReceivedAt,
                              OffsetDateTime offlineSince, String liveStatus, Double lat, Double lon,
                              OffsetDateTime fixTime, Boolean fixValid, Integer satellites, Double speedKmh,
                              Boolean ignition, Integer gsmSignal, Integer supplyVoltageMv, Integer batteryVoltageMv,
                              @JsonRawValue String readings, long positions24h, long quarantined,
                              List<ReadingSeen> readingsSeen) {
    }

    @GetMapping("/tenants/{id}/users")
    public List<ClientUser> users(@PathVariable long id) {
        requireTenant(id);
        return db.jdbc().sql("""
                        SELECT id, email, display_name, role, status, last_login_at, created_at
                        FROM app_user WHERE tenant_id = :t ORDER BY email""")
                .param("t", id).query(ClientUser.class).list();
    }

    @GetMapping("/tenants/{id}/vehicles")
    public List<ClientVehicle> vehicles(@PathVariable long id) {
        requireTenant(id);
        return db.jdbc().sql(VEHICLE + " WHERE v.tenant_id = :t ORDER BY v.reg_no").param("t", id)
                .query(ClientVehicle.class).list();
    }

    @PostMapping("/tenants/{id}/vehicles")
    @ResponseStatus(HttpStatus.CREATED)
    public ClientVehicle createVehicle(@PathVariable long id, @Valid @RequestBody ClientVehicleRequest request) {
        if (requireTenant(id)) {
            throw ApiException.badRequest("The internal stock tenant has no vehicles");
        }
        long vehicle = db.jdbc().sql("""
                        INSERT INTO vehicle (tenant_id, reg_no, name, make, model, year, speed_limit_kmh)
                        VALUES (:t, :regNo, :name, :make, :model, :year, :limit) RETURNING id""")
                .param("t", id)
                .param("regNo", request.regNo().trim().toUpperCase())
                .param("name", request.name())
                .param("make", request.make())
                .param("model", request.model())
                .param("year", request.year())
                .param("limit", request.speedLimitKmh())
                .query(Long.class).single();
        return db.jdbc().sql(VEHICLE + " WHERE v.id = :v").param("v", vehicle).query(ClientVehicle.class).single();
    }

    @GetMapping("/devices/{id}/diagnostics")
    public Diagnostics diagnostics(@PathVariable long id) {
        Row row = db.jdbc().sql("""
                        SELECT d.id AS device_id, d.imei, d.model, d.status, d.tenant_id, t.name AS tenant_name,
                               d.vehicle_id, v.reg_no, d.last_seen, d.last_received_at,
                               l.offline_since, l.status AS live_status, l.lat, l.lon, l.fix_time, l.fix_valid,
                               l.satellites, l.speed_kmh, l.ignition,
                               (l.readings ->> 'gsm_signal')::int AS gsm_signal,
                               (l.readings ->> 'ext_voltage_mv')::int AS supply_voltage_mv,
                               (l.readings ->> 'battery_voltage_mv')::int AS battery_voltage_mv,
                               l.readings::text AS readings
                        FROM device d
                        JOIN tenant t ON t.id = d.tenant_id
                        LEFT JOIN vehicle v ON v.tenant_id = d.tenant_id AND v.id = d.vehicle_id
                        LEFT JOIN device_latest l ON l.device_id = d.id
                        WHERE d.id = :id""")
                .param("id", id).query(Row.class).optional().orElseThrow(() -> ApiException.notFound("Device"));
        long positions = db.jdbc().sql("""
                        SELECT count(*) FROM position WHERE device_id = :id AND device_time >= now() - interval '24 hours'""")
                .param("id", id).query(Long.class).single();
        long quarantined = db.jdbc().sql("SELECT count(*) FROM position_quarantine WHERE imei = :imei")
                .param("imei", row.imei()).query(Long.class).single();
        List<ReadingSeen> seen = db.jdbc().sql("""
                        SELECT semantic_key AS key, first_seen, last_seen, sample_value::text AS sample_value
                        FROM device_io_seen WHERE device_id = :id ORDER BY semantic_key""")
                .param("id", id).query(ReadingSeen.class).list();
        return new Diagnostics(row.deviceId(), row.imei(), row.model(), row.status(), row.tenantId(), row.tenantName(),
                row.vehicleId(), row.regNo(), row.lastSeen(), row.lastReceivedAt(), row.offlineSince(), row.liveStatus(),
                row.lat(), row.lon(), row.fixTime(), row.fixValid(), row.satellites(), row.speedKmh(), row.ignition(),
                row.gsmSignal(), row.supplyVoltageMv(), row.batteryVoltageMv(),
                row.readings() == null ? "{}" : row.readings(), positions, quarantined, seen);
    }

    private static final String VEHICLE = """
            SELECT v.id, v.reg_no, v.name, v.make, v.model, v.year, v.speed_limit_kmh, d.id AS device_id, v.archived_at
            FROM vehicle v
            LEFT JOIN device d ON d.tenant_id = v.tenant_id AND d.vehicle_id = v.id AND d.status <> 'RETIRED'""";

    private record Row(long deviceId, String imei, String model, String status, long tenantId, String tenantName,
                       Long vehicleId, String regNo, OffsetDateTime lastSeen, OffsetDateTime lastReceivedAt,
                       OffsetDateTime offlineSince, String liveStatus, Double lat, Double lon, OffsetDateTime fixTime,
                       Boolean fixValid, Integer satellites, Double speedKmh, Boolean ignition, Integer gsmSignal,
                       Integer supplyVoltageMv, Integer batteryVoltageMv, String readings) {
    }

    /** @return whether the tenant is the internal stock tenant; 404 when there is no such tenant */
    private boolean requireTenant(long id) {
        return db.jdbc().sql("SELECT internal FROM tenant WHERE id = :id").param("id", id)
                .query(Boolean.class).optional().orElseThrow(() -> ApiException.notFound("Tenant"));
    }
}
