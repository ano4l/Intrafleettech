package com.intrafleettech.platform;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.auth.CurrentUser;
import com.intrafleettech.codec.Imei;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.gateway.TraccarClient;
import com.intrafleettech.processing.DeviceProcessor;
import com.intrafleettech.processing.ProcessingScheduler;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Intrafleettech staff: tracker stock, assignment to clients and vehicles, activation and retirement.
 *
 * <p>Life cycle: created as STOCK in the internal tenant; activated (registered in Traccar, so it may connect);
 * assigned to a client and vehicle (history kept in device_assignment); retired (disabled in Traccar); and, if that
 * was a mistake or the unit comes back, reinstated into stock.
 *
 * <p>Every change of ownership or status happens under a lock on the tracker's row, which ingest also takes.
 */
@RestController
@RequestMapping("/api/v1/platform/devices")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class PlatformDeviceController {

    private static final Logger log = LoggerFactory.getLogger(PlatformDeviceController.class);

    private final SystemDb db;
    private final TraccarClient traccar;
    private final Clock clock;
    private final DeviceProcessor processor;
    private final ApplicationEventPublisher events;

    public PlatformDeviceController(SystemDb db, TraccarClient traccar, Clock clock, DeviceProcessor processor,
                                    ApplicationEventPublisher events) {
        this.db = db;
        this.traccar = traccar;
        this.clock = clock;
        this.processor = processor;
        this.events = events;
    }

    /**
     * @param lastSeen       time of the newest record the tracker has sent
     * @param lastReceivedAt when anything last arrived from it
     */
    public record Device(long id, String imei, String model, long tenantId, Long vehicleId, String simIccid,
                         String simMsisdn, String status, Long traccarDeviceId, String configProfile,
                         OffsetDateTime lastSeen, OffsetDateTime lastReceivedAt, String ignitionSource,
                         Integer offlineAfterS, OffsetDateTime createdAt) {
    }

    /**
     * @param ignitionSource AUTO (the ignition reading once the tracker delivers it, movement until then),
     *                       IGNITION, or MOVEMENT for a tracker whose ignition wire is not connected
     * @param offlineAfterS  seconds of silence before the tracker counts as offline; null for the default
     */
    public record DeviceSettingsRequest(
            @NotNull @Pattern(regexp = "AUTO|IGNITION|MOVEMENT") String ignitionSource,
            @Min(60) @Max(2_592_000) Integer offlineAfterS
    ) {
    }

    /** Derive the tracker's trips and events again from {@code from}; null means from its first record. */
    public record ReprocessRequest(Instant from) {
    }

    public record CreateDeviceRequest(
            @NotBlank @Pattern(regexp = "^[0-9]{15}$") String imei,
            @NotNull @Pattern(regexp = "FMC150|FMC920") String model,
            @Size(max = 22) String simIccid,
            @Size(max = 20) String simMsisdn,
            @Size(max = 60) String configProfile
    ) {
    }

    /** Move a tracker to a client (and optionally a vehicle). effectiveFrom defaults to now. */
    public record AssignRequest(@NotNull Long tenantId, Long vehicleId, Instant effectiveFrom, Boolean confirmLongBackdate) {
    }

    /** An effectiveFrom further back than this must be confirmed (AssignRequest.confirmLongBackdate). */
    static final Duration MAX_BACKDATE = Duration.ofDays(90);

    /**
     * @param validFrom null for the stock entry a tracker starts with (it has no beginning)
     * @param validTo   null for the assignment in force
     */
    public record Assignment(long id, long tenantId, Long vehicleId, OffsetDateTime validFrom, OffsetDateTime validTo) {
    }

    private static final String COLUMNS = """
            id, imei, model, tenant_id, vehicle_id, sim_iccid, sim_msisdn, status, traccar_device_id, config_profile,
            last_seen, last_received_at, ignition_source, offline_after_s, created_at""";

    @GetMapping
    public List<Device> list() {
        return db.jdbc().sql("SELECT " + COLUMNS + " FROM device ORDER BY imei").query(Device.class).list();
    }

    @GetMapping("/{id}")
    public Device get(@PathVariable long id) {
        return db.jdbc().sql("SELECT " + COLUMNS + " FROM device WHERE id = :id").param("id", id)
                .query(Device.class).optional().orElseThrow(() -> ApiException.notFound("Device"));
    }

    @GetMapping("/{id}/assignments")
    public List<Assignment> assignments(@PathVariable long id) {
        get(id);
        return db.jdbc().sql("""
                        SELECT id, tenant_id, vehicle_id, NULLIF(valid_from, '-infinity') AS valid_from, valid_to
                        FROM device_assignment WHERE device_id = :id ORDER BY device_assignment.valid_from""")
                .param("id", id).query(Assignment.class).list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Device create(@Valid @RequestBody CreateDeviceRequest request) {
        if (!Imei.isValid(request.imei()) || request.imei().chars().allMatch(c -> c == '0')) {
            throw ApiException.badRequest("IMEI check digit is wrong; re-read the label");
        }
        db.jdbc().sql("SELECT status FROM device WHERE imei = :imei").param("imei", request.imei())
                .query(String.class).optional().ifPresent(status -> {
                    throw ApiException.conflict("RETIRED".equals(status)
                            ? "This tracker is already registered and retired; reinstate it instead of adding it again"
                            : "This tracker is already registered");
                });
        Long creator = CurrentUser.get().userId();
        long id = db.tx().execute(status -> {
            long deviceId = db.jdbc().sql("""
                            INSERT INTO device (imei, model, tenant_id, sim_iccid, sim_msisdn, config_profile)
                            VALUES (:imei, :model, (SELECT id FROM tenant WHERE internal), :iccid, :msisdn, :profile)
                            RETURNING id""")
                    .param("imei", request.imei())
                    .param("model", request.model())
                    .param("iccid", request.simIccid())
                    .param("msisdn", request.simMsisdn())
                    .param("profile", request.configProfile())
                    .query(Long.class).single();
            // Open-ended start: records from before the tracker was registered still resolve to a tenant.
            db.jdbc().sql("""
                            INSERT INTO device_assignment (device_id, tenant_id, vehicle_id, valid_from, created_by)
                            VALUES (:device, (SELECT id FROM tenant WHERE internal), NULL, '-infinity', :creator)""")
                    .param("device", deviceId).param("creator", creator).update();
            return deviceId;
        });
        return get(id);
    }

    private record Locked(String imei, String status) {
    }

    /**
     * Locks the tracker's row for the rest of the transaction. Ingest takes the same lock before it reads the
     * tracker's assignment (TelemetrySink), so nothing is stored for this tracker while its ownership changes.
     */
    private Locked lock(long id) {
        return db.jdbc().sql("SELECT imei, status FROM device WHERE id = :id FOR UPDATE").param("id", id)
                .query(Locked.class).optional().orElseThrow(() -> ApiException.notFound("Device"));
    }

    private record OpenAssignment(long tenantId, Long vehicleId, OffsetDateTime validFrom) {
    }

    /**
     * Reassigns the tracker. Records with a device time at or after effectiveFrom belong to the new tenant and
     * vehicle, including records already stored and records uploaded late; earlier records keep the old ones.
     *
     * <p>Asking again for what is already in place changes nothing (a repeated request is safe).
     */
    @PostMapping("/{id}/assign")
    public Device assign(@PathVariable long id, @Valid @RequestBody AssignRequest request) {
        Instant now = clock.instant();
        Instant from = request.effectiveFrom() == null ? now : request.effectiveFrom();
        if (from.isAfter(now.plusSeconds(60))) {
            throw ApiException.badRequest("effectiveFrom cannot be in the future");
        }
        // Everything stored from effectiveFrom onwards moves to the new client, so a slip of the year would hand over
        // a tracker's whole past. Far back needs to be said twice.
        if (from.isBefore(now.minus(MAX_BACKDATE)) && !Boolean.TRUE.equals(request.confirmLongBackdate())) {
            throw ApiException.badRequest("effectiveFrom is more than " + MAX_BACKDATE.toDays()
                    + " days ago; send confirmLongBackdate=true if that is intended");
        }
        Long creator = CurrentUser.get().userId();
        boolean[] historyMoved = {false};
        db.tx().executeWithoutResult(status -> {
            Locked device = lock(id);
            if ("RETIRED".equals(device.status())) {
                throw ApiException.conflict("A retired tracker cannot be assigned");
            }
            String tenantStatus = db.jdbc().sql("SELECT status FROM tenant WHERE id = :t")
                    .param("t", request.tenantId()).query(String.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Tenant"));
            if (!"ACTIVE".equals(tenantStatus)) {
                throw ApiException.conflict("The tenant is suspended");
            }
            if (request.vehicleId() != null) {
                // FOR SHARE: the vehicle cannot be archived until this assignment is committed.
                boolean vehicleOk = db.jdbc().sql("""
                                SELECT id FROM vehicle WHERE id = :v AND tenant_id = :t AND archived_at IS NULL FOR SHARE""")
                        .param("v", request.vehicleId()).param("t", request.tenantId()).query(Long.class).optional().isPresent();
                if (!vehicleOk) {
                    throw ApiException.badRequest("The vehicle does not belong to that tenant");
                }
            }
            OpenAssignment open = db.jdbc().sql("""
                            SELECT tenant_id, vehicle_id, NULLIF(valid_from, '-infinity') AS valid_from
                            FROM device_assignment WHERE device_id = :id AND valid_to IS NULL""")
                    .param("id", id).query(OpenAssignment.class).optional().orElse(null);
            if (open != null && open.tenantId() == request.tenantId()
                    && java.util.Objects.equals(open.vehicleId(), request.vehicleId())
                    && (request.effectiveFrom() == null
                        || (open.validFrom() != null && open.validFrom().toInstant().equals(from)))) {
                return; // already so
            }
            if (open != null && open.validFrom() != null && !open.validFrom().toInstant().isBefore(from)) {
                throw ApiException.conflict("effectiveFrom must be later than the start of the current assignment");
            }
            if (request.vehicleId() != null) {
                boolean taken = db.jdbc().sql("""
                                SELECT EXISTS (SELECT 1 FROM device_assignment
                                               WHERE vehicle_id = :v AND device_id <> :id
                                                 AND (valid_to IS NULL OR valid_to > :from))""")
                        .param("v", request.vehicleId()).param("id", id).param("from", utc(from))
                        .query(Boolean.class).single();
                if (taken) {
                    throw ApiException.conflict("Another tracker is, or was after effectiveFrom, on that vehicle; "
                            + "move it first or choose a later effectiveFrom");
                }
            }
            db.jdbc().sql("UPDATE device_assignment SET valid_to = :from WHERE device_id = :id AND valid_to IS NULL")
                    .param("from", utc(from)).param("id", id).update();
            db.jdbc().sql("""
                            INSERT INTO device_assignment (device_id, tenant_id, vehicle_id, valid_from, created_by)
                            VALUES (:id, :tenant, :vehicle, :from, :creator)""")
                    .param("id", id).param("tenant", request.tenantId()).param("vehicle", request.vehicleId())
                    .param("from", utc(from)).param("creator", creator).update();
            db.jdbc().sql("UPDATE device SET tenant_id = :tenant, vehicle_id = :vehicle WHERE id = :id")
                    .param("tenant", request.tenantId()).param("vehicle", request.vehicleId()).param("id", id).update();
            // Records already stored from effectiveFrom onwards move with the tracker. They keep their ingest_seq, so
            // the engine would not notice: it is asked, in this transaction, to derive the tracker again from
            // effectiveFrom. Trips and events from then on follow the positions to the new client.
            int moved = db.jdbc().sql("""
                            UPDATE position SET tenant_id = :tenant, vehicle_id = :vehicle
                            WHERE device_id = :id AND device_time >= :from""")
                    .param("tenant", request.tenantId()).param("vehicle", request.vehicleId())
                    .param("id", id).param("from", utc(from)).update();
            // The live rows belonged to the old client. The live position is rebuilt from the newest record that
            // moved, so a parked tracker shows up for its new client at once; the readings-seen list fills again
            // with the next record.
            db.jdbc().sql("DELETE FROM device_latest WHERE device_id = :id").param("id", id).update();
            db.jdbc().sql("DELETE FROM device_io_seen WHERE device_id = :id").param("id", id).update();
            if (moved > 0) {
                db.jdbc().sql("""
                                INSERT INTO device_latest (device_id, tenant_id, vehicle_id, device_time, server_time, lat,
                                    lon, fix_time, speed_kmh, course, satellites, fix_valid, ignition, movement, readings)
                                SELECT p.device_id, p.tenant_id, p.vehicle_id, p.device_time, p.server_time, f.lat, f.lon,
                                       f.device_time, p.speed_kmh, p.course, p.satellites, p.fix_valid, p.ignition,
                                       p.movement, p.readings
                                FROM (SELECT * FROM position WHERE device_id = :id AND device_time >= :from
                                      ORDER BY device_time DESC, event_io_id DESC LIMIT 1) p
                                LEFT JOIN LATERAL (SELECT lat, lon, device_time FROM position
                                                   WHERE device_id = :id AND device_time >= :from AND lat IS NOT NULL
                                                   ORDER BY device_time DESC LIMIT 1) f ON true""")
                        .param("id", id).param("from", utc(from)).update();
                processor.request(id, from, "assignment");
                historyMoved[0] = true;
            }
        });
        if (historyMoved[0]) {
            events.publishEvent(new ProcessingScheduler.Wake(id));
        }
        return get(id);
    }

    /**
     * Changes how the tracker's data is read. A new ignition source changes where every trip begins and ends, so
     * the tracker's whole history is derived again.
     */
    @PutMapping("/{id}/settings")
    public Device settings(@PathVariable long id, @Valid @RequestBody DeviceSettingsRequest request) {
        boolean rederive = db.tx().execute(status -> {
            String before = db.jdbc().sql("SELECT ignition_source FROM device WHERE id = :id FOR UPDATE").param("id", id)
                    .query(String.class).optional().orElseThrow(() -> ApiException.notFound("Device"));
            db.jdbc().sql("UPDATE device SET ignition_source = :source, offline_after_s = :offline WHERE id = :id")
                    .param("source", request.ignitionSource()).param("offline", request.offlineAfterS())
                    .param("id", id).update();
            if (before.equals(request.ignitionSource())) {
                return false;
            }
            processor.request(id, null, "ignition source");
            return true;
        });
        if (rederive) {
            events.publishEvent(new ProcessingScheduler.Wake(id));
        }
        return get(id);
    }

    /**
     * Derives the tracker's trips and events again from its stored positions, for example after a client's trip
     * rules or a vehicle's speed limit changed. The result replaces what was derived before; acknowledgements of
     * events that are derived again are kept. Runs in the background.
     */
    @PostMapping("/{id}/reprocess")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void reprocess(@PathVariable long id, @RequestBody(required = false) ReprocessRequest request) {
        get(id);
        processor.request(id, request == null ? null : request.from(), "staff");
        events.publishEvent(new ProcessingScheduler.Wake(id));
    }

    /**
     * Marks the tracker ACTIVE, then registers it in Traccar so its connections are accepted.
     *
     * <p>The registry goes first. If Traccar cannot be reached, the tracker stays ACTIVE and unregistered: Traccar
     * refuses it, so it keeps its records, and the sync job registers it within minutes. The other order could leave
     * a tracker that Traccar accepts (and acknowledges) while the registry still calls it stock, whose records would
     * be quarantined instead of stored.
     */
    @PostMapping("/{id}/activate")
    public Device activate(@PathVariable long id) {
        String imei = db.tx().execute(status -> {
            Locked device = lock(id);
            if ("RETIRED".equals(device.status())) {
                throw ApiException.conflict("A retired tracker cannot be activated; reinstate it first");
            }
            db.jdbc().sql("UPDATE device SET status = 'ACTIVE' WHERE id = :id").param("id", id).update();
            return device.imei();
        });
        try {
            long traccarId = traccar.ensureRegistered(imei, imei);
            int updated = db.jdbc().sql("UPDATE device SET traccar_device_id = :t WHERE id = :id AND status = 'ACTIVE'")
                    .param("t", traccarId).param("id", id).update();
            if (updated == 0) {
                traccar.disable(imei); // retired in the meantime
            }
        } catch (TraccarClient.TraccarException e) {
            log.warn("Tracker {} is ACTIVE but could not be registered in Traccar; the sync job will do it: {}", imei, e.getMessage());
            throw ApiException.badGateway("The tracker is marked active, but the gateway could not be reached to register "
                    + "it. That will be done automatically within a few minutes; there is no need to repeat this.");
        }
        return get(id);
    }

    /**
     * Ends the tracker's assignment and disables it in Traccar. Its history stays. Works while Traccar is down: the
     * sync job disables it there later, and anything it sends meanwhile has no owner and goes to quarantine.
     */
    @PostMapping("/{id}/retire")
    public Device retire(@PathVariable long id) {
        Instant now = clock.instant();
        String imei = db.tx().execute(status -> {
            Locked device = lock(id);
            if (!"RETIRED".equals(device.status())) {
                db.jdbc().sql("UPDATE device SET status = 'RETIRED', vehicle_id = NULL WHERE id = :id").param("id", id).update();
                // Close the assignment: records dated after retirement have no owner and go to quarantine; records
                // from before it that arrive late are still stored.
                db.jdbc().sql("""
                                UPDATE device_assignment SET valid_to = GREATEST(:now, valid_from + interval '1 second')
                                WHERE device_id = :id AND valid_to IS NULL""")
                        .param("id", id).param("now", utc(now)).update();
                db.jdbc().sql("DELETE FROM device_latest WHERE device_id = :id").param("id", id).update();
                db.jdbc().sql("DELETE FROM device_io_seen WHERE device_id = :id").param("id", id).update();
            }
            return device.imei();
        });
        try {
            traccar.disable(imei);
        } catch (TraccarClient.TraccarException e) {
            log.warn("Tracker {} is RETIRED but could not be disabled in Traccar; the sync job will do it: {}", imei, e.getMessage());
        }
        return get(id);
    }

    /** Puts a retired tracker back into stock (retired by mistake, or returned and refitted). Its history stays. */
    @PostMapping("/{id}/reinstate")
    public Device reinstate(@PathVariable long id) {
        Instant now = clock.instant();
        Long creator = CurrentUser.get().userId();
        db.tx().executeWithoutResult(status -> {
            Locked device = lock(id);
            if (!"RETIRED".equals(device.status())) {
                throw ApiException.conflict("Only a retired tracker can be reinstated");
            }
            db.jdbc().sql("""
                            UPDATE device SET status = 'STOCK', vehicle_id = NULL, tenant_id = (SELECT id FROM tenant WHERE internal)
                            WHERE id = :id""")
                    .param("id", id).update();
            db.jdbc().sql("""
                            INSERT INTO device_assignment (device_id, tenant_id, vehicle_id, valid_from, created_by)
                            SELECT :id, (SELECT id FROM tenant WHERE internal), NULL,
                                   GREATEST(:now, COALESCE(max(valid_to), :now)), CAST(:creator AS bigint)
                            FROM device_assignment WHERE device_id = :id""")
                    .param("id", id).param("now", utc(now)).param("creator", creator).update();
        });
        return get(id);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
