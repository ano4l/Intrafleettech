package com.intrafleettech.registry;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.validation.Valid;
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

/** The current client's drivers. Deleting archives, so past trips keep their driver. */
@RestController
@RequestMapping("/api/v1/drivers")
public class DriverController {

    private final Drivers drivers;

    public DriverController(Drivers drivers) {
        this.drivers = drivers;
    }

    public record Driver(long id, String name, String phone, String licenceNo, OffsetDateTime archivedAt,
                         OffsetDateTime createdAt) {
    }

    public record DriverRequest(@NotBlank @Size(max = 100) String name, @Size(max = 30) String phone,
                                @Size(max = 40) String licenceNo) {
    }

    @GetMapping
    public List<Driver> list(@RequestParam(defaultValue = "false") boolean includeArchived) {
        return drivers.list(includeArchived);
    }

    @GetMapping("/{id}")
    public Driver get(@PathVariable long id) {
        return drivers.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Driver create(@Valid @RequestBody DriverRequest request) {
        return drivers.create(request);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public Driver update(@PathVariable long id, @Valid @RequestBody DriverRequest request) {
        return drivers.update(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAnyRole('TENANT_ADMIN', 'DISPATCHER')")
    public void archive(@PathVariable long id) {
        drivers.archive(id);
    }

    @Service
    @Transactional
    public static class Drivers {

        private static final String COLUMNS = "id, name, phone, licence_no, archived_at, created_at";

        private final TenantDb db;

        public Drivers(TenantDb db) {
            this.db = db;
        }

        @Transactional(readOnly = true)
        public List<Driver> list(boolean includeArchived) {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM driver WHERE tenant_id = :tenant"
                            + (includeArchived ? "" : " AND archived_at IS NULL") + " ORDER BY name")
                    .param("tenant", TenantContext.requireTenantId())
                    .query(Driver.class).list();
        }

        @Transactional(readOnly = true)
        public Driver get(long id) {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM driver WHERE tenant_id = :tenant AND id = :id")
                    .param("tenant", TenantContext.requireTenantId()).param("id", id)
                    .query(Driver.class).optional().orElseThrow(() -> ApiException.notFound("Driver"));
        }

        public Driver create(DriverRequest request) {
            long id = db.jdbc().sql("""
                            INSERT INTO driver (tenant_id, name, phone, licence_no) VALUES (:tenant, :name, :phone, :licence)
                            RETURNING id""")
                    .param("tenant", TenantContext.requireTenantId())
                    .param("name", request.name().trim())
                    .param("phone", request.phone())
                    .param("licence", request.licenceNo())
                    .query(Long.class).single();
            return get(id);
        }

        public Driver update(long id, DriverRequest request) {
            int updated = db.jdbc().sql("""
                            UPDATE driver SET name = :name, phone = :phone, licence_no = :licence
                            WHERE tenant_id = :tenant AND id = :id AND archived_at IS NULL""")
                    .param("tenant", TenantContext.requireTenantId())
                    .param("id", id)
                    .param("name", request.name().trim())
                    .param("phone", request.phone())
                    .param("licence", request.licenceNo())
                    .update();
            if (updated == 0) {
                throw ApiException.notFound("Driver");
            }
            return get(id);
        }

        public void archive(long id) {
            int updated = db.jdbc().sql("UPDATE driver SET archived_at = now() WHERE tenant_id = :tenant AND id = :id AND archived_at IS NULL")
                    .param("tenant", TenantContext.requireTenantId()).param("id", id).update();
            if (updated == 0) {
                get(id); // 404 if it does not exist; archiving twice is harmless
            }
        }
    }
}
