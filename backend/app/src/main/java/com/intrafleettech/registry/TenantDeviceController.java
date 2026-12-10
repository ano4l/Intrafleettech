package com.intrafleettech.registry;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

/** Read-only view of the trackers assigned to the current client. Only platform staff change trackers. */
@RestController
@RequestMapping("/api/v1/devices")
public class TenantDeviceController {

    private final TenantDevices devices;

    public TenantDeviceController(TenantDevices devices) {
        this.devices = devices;
    }

    public record TenantDevice(long id, String imei, String model, Long vehicleId, String status,
                               OffsetDateTime lastSeen) {
    }

    @GetMapping
    public List<TenantDevice> list() {
        return devices.list();
    }

    @GetMapping("/{id}")
    public TenantDevice get(@PathVariable long id) {
        return devices.get(id);
    }

    @Service
    @Transactional(readOnly = true)
    public static class TenantDevices {

        private static final String COLUMNS = "id, imei, model, vehicle_id, status, last_seen";

        private final TenantDb db;

        public TenantDevices(TenantDb db) {
            this.db = db;
        }

        public List<TenantDevice> list() {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM device WHERE tenant_id = :tenant AND status <> 'RETIRED' ORDER BY imei")
                    .param("tenant", TenantContext.requireTenantId())
                    .query(TenantDevice.class).list();
        }

        public TenantDevice get(long id) {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM device WHERE tenant_id = :tenant AND id = :id")
                    .param("tenant", TenantContext.requireTenantId()).param("id", id)
                    .query(TenantDevice.class).optional().orElseThrow(() -> ApiException.notFound("Device"));
        }
    }
}
