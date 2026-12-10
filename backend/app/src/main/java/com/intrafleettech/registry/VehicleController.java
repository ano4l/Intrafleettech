package com.intrafleettech.registry;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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

import java.time.OffsetDateTime;
import java.util.List;

/** The current client's vehicles. Deleting archives, so history keeps its vehicle. */
@RestController
@RequestMapping("/api/v1/vehicles")
public class VehicleController {

    private final Vehicles vehicles;

    public VehicleController(Vehicles vehicles) {
        this.vehicles = vehicles;
    }

    public record Vehicle(long id, String regNo, String name, String make, String model, Integer year,
                          Integer speedLimitKmh, boolean requiresDriverTag, OffsetDateTime archivedAt,
                          OffsetDateTime createdAt) {
    }

    public record VehicleRequest(
            @NotBlank @Size(max = 20) String regNo,
            @Size(max = 100) String name,
            @Size(max = 60) String make,
            @Size(max = 60) String model,
            @Min(1950) @Max(2100) Integer year,
            @Min(10) @Max(200) Integer speedLimitKmh,
            Boolean requiresDriverTag
    ) {
    }

    @GetMapping
    public List<Vehicle> list(@RequestParam(defaultValue = "false") boolean includeArchived) {
        return vehicles.list(includeArchived);
    }

    @GetMapping("/{id}")
    public Vehicle get(@PathVariable long id) {
        return vehicles.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Vehicle create(@Valid @RequestBody VehicleRequest request) {
        return vehicles.create(request);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Vehicle update(@PathVariable long id, @Valid @RequestBody VehicleRequest request) {
        return vehicles.update(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public void archive(@PathVariable long id) {
        vehicles.archive(id);
    }

    @Service
    @Transactional
    public static class Vehicles {

        private static final String COLUMNS = """
                id, reg_no, name, make, model, year, speed_limit_kmh, requires_driver_tag, archived_at, created_at""";

        private final TenantDb db;

        public Vehicles(TenantDb db) {
            this.db = db;
        }

        @Transactional(readOnly = true)
        public List<Vehicle> list(boolean includeArchived) {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM vehicle WHERE tenant_id = :tenant"
                            + (includeArchived ? "" : " AND archived_at IS NULL") + " ORDER BY reg_no")
                    .param("tenant", TenantContext.requireTenantId())
                    .query(Vehicle.class).list();
        }

        @Transactional(readOnly = true)
        public Vehicle get(long id) {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM vehicle WHERE tenant_id = :tenant AND id = :id")
                    .param("tenant", TenantContext.requireTenantId()).param("id", id)
                    .query(Vehicle.class).optional().orElseThrow(() -> ApiException.notFound("Vehicle"));
        }

        public Vehicle create(VehicleRequest request) {
            long id = db.jdbc().sql("""
                            INSERT INTO vehicle (tenant_id, reg_no, name, make, model, year, speed_limit_kmh, requires_driver_tag)
                            VALUES (:tenant, :regNo, :name, :make, :model, :year, :speedLimit, :requiresTag)
                            RETURNING id""")
                    .param("tenant", TenantContext.requireTenantId())
                    .param("regNo", request.regNo().trim().toUpperCase())
                    .param("name", request.name())
                    .param("make", request.make())
                    .param("model", request.model())
                    .param("year", request.year())
                    .param("speedLimit", request.speedLimitKmh())
                    .param("requiresTag", Boolean.TRUE.equals(request.requiresDriverTag()))
                    .query(Long.class).single();
            return get(id);
        }

        public Vehicle update(long id, VehicleRequest request) {
            int updated = db.jdbc().sql("""
                            UPDATE vehicle SET reg_no = :regNo, name = :name, make = :make, model = :model, year = :year,
                                   speed_limit_kmh = :speedLimit, requires_driver_tag = :requiresTag
                            WHERE tenant_id = :tenant AND id = :id AND archived_at IS NULL""")
                    .param("tenant", TenantContext.requireTenantId())
                    .param("id", id)
                    .param("regNo", request.regNo().trim().toUpperCase())
                    .param("name", request.name())
                    .param("make", request.make())
                    .param("model", request.model())
                    .param("year", request.year())
                    .param("speedLimit", request.speedLimitKmh())
                    .param("requiresTag", Boolean.TRUE.equals(request.requiresDriverTag()))
                    .update();
            if (updated == 0) {
                throw ApiException.notFound("Vehicle");
            }
            return get(id);
        }

        public void archive(long id) {
            long tenant = TenantContext.requireTenantId();
            // Locked first: a tracker cannot be assigned to the vehicle between the check below and the archiving.
            db.jdbc().sql("SELECT id FROM vehicle WHERE tenant_id = :tenant AND id = :id FOR UPDATE")
                    .param("tenant", tenant).param("id", id).query(Long.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Vehicle"));
            boolean fitted = db.jdbc().sql("""
                            SELECT EXISTS (SELECT 1 FROM device
                                           WHERE tenant_id = :tenant AND vehicle_id = :id AND status <> 'RETIRED')""")
                    .param("tenant", tenant).param("id", id).query(Boolean.class).single();
            if (fitted) {
                throw ApiException.conflict("A tracker is fitted to this vehicle; ask Intrafleettech to move it first");
            }
            db.jdbc().sql("UPDATE vehicle SET archived_at = now() WHERE tenant_id = :tenant AND id = :id AND archived_at IS NULL")
                    .param("tenant", tenant).param("id", id).update();
        }
    }
}
