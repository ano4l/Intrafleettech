package com.intrafleettech.processing;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.config.IftProperties;
import com.intrafleettech.ingest.TelemetrySink;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Decides when trackers are processed (progress.md P3-1):
 * <ul>
 *   <li>the sink's event marks a tracker as having new positions; a pass every second processes the marked ones,
 *       a few at a time;</li>
 *   <li>a sweep every minute marks every tracker that has work the event did not announce: positions stored just
 *       before a restart, a rewind that was asked for, a state written by an older version of the engine;</li>
 *   <li>a check every minute raises OFFLINE for trackers that have gone silent, which no position can trigger.</li>
 * </ul>
 * Marks are kept in memory only; the sweep is what makes that safe.
 */
@Component
@ConditionalOnProperty(prefix = "ift.processing", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ProcessingScheduler {

    /** Published when something other than new positions gives a tracker work (a rewind request). */
    public record Wake(long deviceId) {
    }

    private static final Logger log = LoggerFactory.getLogger(ProcessingScheduler.class);
    /** How long a tracker whose rewind was put off is left alone before it is tried again. */
    private static final long RETRY_DEFERRED_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final DeviceProcessor processor;
    private final OfflineCheck offline;
    private final SystemDb db;
    private final MeterRegistry meters;
    private final ExecutorService workers;
    private final Set<Long> marked = ConcurrentHashMap.newKeySet();
    private final Map<Long, Long> notBefore = new ConcurrentHashMap<>();

    public ProcessingScheduler(DeviceProcessor processor, OfflineCheck offline, SystemDb db, MeterRegistry meters,
                               IftProperties properties) {
        this.processor = processor;
        this.offline = offline;
        this.db = db;
        this.meters = meters;
        int threads = properties.processing() == null || properties.processing().workers() <= 0
                ? 2 : properties.processing().workers();
        this.workers = Executors.newFixedThreadPool(threads,
                Thread.ofPlatform().name("ift-processing-", 0).daemon(true).factory());
        meters.gauge("ift.processing.marked", marked, Set::size);
    }

    @EventListener
    public void onPositions(TelemetrySink.PositionsIngested event) {
        for (TelemetrySink.Ingested position : event.positions()) {
            marked.add(position.deviceId());
        }
    }

    @EventListener
    public void onWake(Wake wake) {
        notBefore.remove(wake.deviceId());
        marked.add(wake.deviceId());
    }

    /** Processes every marked tracker that is due. */
    @Scheduled(fixedDelayString = "${ift.processing.interval:1s}", initialDelayString = "${ift.processing.initial-delay:PT5S}")
    public void pass() {
        long now = System.nanoTime();
        List<Long> due = new ArrayList<>();
        for (Long deviceId : marked) {
            Long after = notBefore.get(deviceId);
            if (after == null || now - after >= 0) {
                due.add(deviceId);
            }
        }
        if (due.isEmpty()) {
            return;
        }
        List<Future<?>> running = new ArrayList<>();
        for (Long deviceId : due) {
            // Unmark first: positions that arrive while the tracker is being processed mark it again.
            marked.remove(deviceId);
            notBefore.remove(deviceId);
            running.add(workers.submit(() -> one(deviceId)));
        }
        for (Future<?> future : running) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Processing task failed", e);
            }
        }
    }

    private void one(long deviceId) {
        try {
            // A tracker may have more outstanding than one run takes (it never does today; a run takes everything).
            DeviceProcessor.Result result = processor.process(deviceId);
            if (result.outcome() == DeviceProcessor.Outcome.DEFERRED) {
                notBefore.put(deviceId, System.nanoTime() + RETRY_DEFERRED_NANOS);
                marked.add(deviceId);
            }
        } catch (Exception e) {
            // Left for the sweep: retrying a tracker that fails every second would only fill the log.
            meters.counter("ift.processing.failures").increment();
            log.warn("Processing tracker {} failed; the sweep will try it again: {}", deviceId, e.toString());
        }
    }

    /** Marks every tracker that has outstanding work, whether or not anything announced it. */
    @Scheduled(fixedDelayString = "${ift.processing.sweep-interval:60s}", initialDelayString = "${ift.processing.sweep-initial-delay:PT10S}")
    public void sweep() {
        try {
            List<Long> behind = outstanding();
            marked.addAll(behind);
            meters.counter("ift.processing.sweeps").increment();
        } catch (Exception e) {
            log.warn("Processing sweep failed: {}", e.toString());
        }
    }

    /** Trackers with positions not yet processed, a rewind request, or a state from another engine version. */
    public List<Long> outstanding() {
        return db.jdbc().sql("""
                        SELECT d.id FROM device d LEFT JOIN device_state s ON s.device_id = d.id
                        WHERE (d.last_seen IS NOT NULL AND EXISTS (
                                  SELECT 1 FROM position p
                                  WHERE p.device_id = d.id AND p.ingest_seq > COALESCE(s.last_processed_seq, 0)))
                           OR EXISTS (SELECT 1 FROM processing_request r WHERE r.device_id = d.id)
                           OR (s.device_id IS NOT NULL AND s.state_version <> :v)""")
                .param("v", EngineState.VERSION).query(Long.class).list();
    }

    @Scheduled(fixedDelayString = "${ift.processing.offline-check-interval:60s}", initialDelayString = "${ift.processing.offline-initial-delay:PT60S}")
    public void offlineCheck() {
        try {
            offline.run();
        } catch (Exception e) {
            log.warn("Offline check failed: {}", e.toString());
        }
    }

    /**
     * Old checkpoints are thinned to the first of each day: a record that arrives more than two weeks late is
     * rare, and replaying up to a day for it is cheap.
     */
    @Scheduled(fixedDelayString = "PT6H", initialDelayString = "PT10M")
    public void thinCheckpoints() {
        try {
            int removed = db.jdbc().sql("""
                            DELETE FROM device_checkpoint c
                            WHERE c.boundary < now() - interval '14 days'
                              AND EXISTS (SELECT 1 FROM device_checkpoint o
                                          WHERE o.device_id = c.device_id AND o.boundary < c.boundary
                                            AND o.boundary >= date_trunc('day', c.boundary))""")
                    .update();
            if (removed > 0) {
                log.info("Removed {} old checkpoints", removed);
            }
        } catch (Exception e) {
            log.warn("Thinning checkpoints failed: {}", e.toString());
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
