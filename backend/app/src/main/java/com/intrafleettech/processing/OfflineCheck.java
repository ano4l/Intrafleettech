package com.intrafleettech.processing;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * Marks trackers from which nothing has arrived for too long as OFFLINE and raises the event (progress.md P3-2).
 *
 * <p>This is the one part of processing that reads the clock, because no position can report its own absence. It
 * therefore stays out of the engine: the flag is its own column on the live row, and OFFLINE events are neither
 * made nor removed by a replay. Both are cleared by the next run of the processor that finds new positions.
 *
 * <p>"Too long" is the tracker's own value if staff set one, else the application's: twice the parked reporting
 * interval plus the send interval.
 */
@Service
public class OfflineCheck {

    private final SystemDb db;
    private final MeterRegistry meters;
    private final Duration offlineAfter;

    public OfflineCheck(SystemDb db, MeterRegistry meters, IftProperties properties) {
        this.db = db;
        this.meters = meters;
        this.offlineAfter = properties.processing() == null || properties.processing().offlineAfter() == null
                ? Duration.ofSeconds(7_320) : properties.processing().offlineAfter();
    }

    /** Returns how many trackers were newly marked. Each is its own short transaction. */
    public int run() {
        List<Long> silent = db.jdbc().sql("""
                        SELECT l.device_id FROM device_latest l JOIN device d ON d.id = l.device_id
                        WHERE d.status = 'ACTIVE' AND l.offline_since IS NULL AND d.last_received_at IS NOT NULL
                          AND d.last_received_at < now() - make_interval(secs => COALESCE(d.offline_after_s, :default))""")
                .param("default", offlineAfter.toSeconds()).query(Long.class).list();
        int marked = 0;
        for (Long deviceId : silent) {
            // The condition is checked again under the row's lock: data may have arrived in between.
            marked += db.tx().execute(status -> db.jdbc().sql("""
                            WITH gone AS (
                                UPDATE device_latest l SET offline_since = d.last_received_at
                                FROM device d
                                WHERE l.device_id = :d AND d.id = l.device_id AND d.status = 'ACTIVE'
                                  AND l.offline_since IS NULL
                                  AND d.last_received_at < now() - make_interval(secs => COALESCE(d.offline_after_s, :default))
                                RETURNING l.device_id, l.tenant_id, l.vehicle_id, l.lat, l.lon, l.device_time,
                                          l.offline_since, l.driver_tag
                            )
                            INSERT INTO event (tenant_id, vehicle_id, device_id, driver_tag, driver_id, type, start_time,
                                               lat, lon, payload, generation)
                            SELECT tenant_id, vehicle_id, device_id, driver_tag,
                                   (SELECT t.driver_id FROM driver_tag t
                                    WHERE t.tenant_id = gone.tenant_id AND t.tag_id = gone.driver_tag),
                                   'OFFLINE', offline_since, lat, lon,
                                   jsonb_build_object('lastRecordTime', device_time), 0
                            FROM gone
                            ON CONFLICT (device_id, type, start_time) DO NOTHING""")
                    .param("d", deviceId).param("default", offlineAfter.toSeconds()).update());
        }
        if (marked > 0) {
            meters.counter("ift.processing.offline").increment(marked);
        }
        return marked;
    }
}
