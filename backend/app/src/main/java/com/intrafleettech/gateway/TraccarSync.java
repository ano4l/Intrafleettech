package com.intrafleettech.gateway;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Keeps Traccar's device list in step with the registry: every ACTIVE tracker registered and enabled, every
 * RETIRED tracker disabled. Repairs drift such as a Traccar database restored from an old backup.
 */
@Component
@ConditionalOnProperty(prefix = "ift.gateway", name = "sync-enabled", havingValue = "true", matchIfMissing = true)
public class TraccarSync {

    private static final Logger log = LoggerFactory.getLogger(TraccarSync.class);

    private final SystemDb db;
    private final TraccarClient traccar;

    public TraccarSync(SystemDb db, TraccarClient traccar) {
        this.db = db;
        this.traccar = traccar;
    }

    private record Row(long id, String imei, String status, Long traccarDeviceId) {
    }

    /**
     * @param repaired registrations created or corrected in Traccar
     * @param unknown  enabled Traccar devices with no ACTIVE or RETIRED tracker in the registry (IMEIs)
     * @param failed   true if Traccar could not be reached, or refused a change for some tracker; the next run
     *                 tries again
     */
    public record SyncSummary(int repaired, List<String> unknown, boolean failed) {
    }

    @Scheduled(fixedDelayString = "${ift.gateway.sync-interval:5m}", initialDelayString = "${ift.gateway.sync-initial-delay:PT20S}")
    public void scheduled() {
        sync();
    }

    public SyncSummary sync() {
        List<Row> rows = db.jdbc().sql("SELECT id, imei, status, traccar_device_id FROM device WHERE status <> 'STOCK'")
                .query(Row.class).list();
        // One call tells what Traccar has; further calls are made only for trackers that are out of step, so a pass
        // costs the same for ten trackers as for ten thousand.
        Map<String, TraccarClient.TraccarDevice> inTraccar = new HashMap<>();
        try {
            traccar.listDevices().forEach(device -> inTraccar.put(device.uniqueId(), device));
        } catch (TraccarClient.TraccarException e) {
            log.warn("Traccar sync skipped: {}", e.getMessage());
            return new SyncSummary(0, List.of(), true);
        }
        int repaired = 0;
        int failures = 0;
        Set<String> known = new HashSet<>();
        for (Row row : rows) {
            known.add(row.imei());
            TraccarClient.TraccarDevice there = inTraccar.get(row.imei());
            boolean inStep = "ACTIVE".equals(row.status())
                    ? there != null && !there.disabled() && Objects.equals(row.traccarDeviceId(), there.id())
                    : there == null || there.disabled();
            if (inStep) {
                continue;
            }
            try {
                // The list of trackers was read a moment ago: look again, so a tracker retired or activated since is
                // not put back.
                String status = db.jdbc().sql("SELECT status FROM device WHERE id = :id").param("id", row.id())
                        .query(String.class).optional().orElse("");
                if ("ACTIVE".equals(status)) {
                    long traccarId = traccar.ensureRegistered(row.imei(), row.imei(), Optional.ofNullable(there));
                    db.jdbc().sql("UPDATE device SET traccar_device_id = :t WHERE id = :id AND status = 'ACTIVE'")
                            .param("t", traccarId).param("id", row.id()).update();
                    repaired++;
                } else if ("RETIRED".equals(status) && there != null) {
                    traccar.disable(there);
                    repaired++;
                }
            } catch (TraccarClient.TraccarException e) {
                // One tracker Traccar will not take must not stop the others from being put right.
                failures++;
                log.warn("Traccar sync could not put tracker {} right: {}", row.imei(), e.getMessage());
            }
        }
        List<String> unknown = inTraccar.values().stream()
                .filter(device -> !device.disabled() && !known.contains(device.uniqueId()))
                .map(TraccarClient.TraccarDevice::uniqueId)
                .sorted()
                .toList();
        if (repaired > 0) {
            log.info("Traccar sync repaired {} device registrations", repaired);
        }
        if (!unknown.isEmpty()) {
            // Not deleted or disabled automatically: someone may be testing a unit. Register it in our registry.
            log.warn("Traccar has {} enabled devices that are not in the registry: {}", unknown.size(), unknown);
        }
        return new SyncSummary(repaired, unknown, failures > 0);
    }
}
