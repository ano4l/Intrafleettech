package com.intrafleettech.processing;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.gateway.TraccarClient;
import com.intrafleettech.ingest.AvlRecordAdapter;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.ingest.TelemetrySink;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import com.intrafleettech.support.ApiTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Processing left to run by itself (progress.md P3-1): the sink's event starts it, a late backlog waits for the
 * tracker to go quiet, and the sweep finds work that nothing announced.
 */
@SpringBootTest(properties = {
        "ift.ingest.tailer.enabled=false",
        "ift.gateway.sync-enabled=false",
        "ift.auth.login-attempts-per-minute=100000",
        "ift.processing.enabled=true",
        "ift.processing.interval=200ms",
        "ift.processing.initial-delay=PT0.2S",
        "ift.processing.rewind-quiet=3s",
        // The sweep and the offline check are called by hand here.
        "ift.processing.sweep-initial-delay=PT6H",
        "ift.processing.offline-initial-delay=PT6H"
})
@AutoConfigureMockMvc
class ProcessingSchedulerTest extends ApiTestSupport {

    @MockitoBean
    private TraccarClient traccar;
    @Autowired
    private TelemetrySink sink;
    @Autowired
    private ProcessingScheduler scheduler;

    @BeforeEach
    void traccarDefaults() {
        when(traccar.ensureRegistered(anyString(), anyString())).thenReturn(4242L);
    }

    private record Tracker(long deviceId, String imei) {
    }

    private Tracker tracker() throws Exception {
        TenantFixture tenant = newTenant("Scheduler");
        long vehicle = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), Map.of("regNo", "SC" + unique()))).get("id").asLong();
        String imei = newImei();
        long device = body(perform(post("/api/v1/platform/devices"), platformToken(), Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platformToken()));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platformToken(), Map.of(
                "tenantId", tenant.tenantId(), "vehicleId", vehicle,
                "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        return new Tracker(device, imei);
    }

    private static List<TelemetryRecord> threeTrips(String imei) {
        Instant start = Instant.now().truncatedTo(ChronoUnit.DAYS).minus(1, ChronoUnit.DAYS).plus(6, ChronoUnit.HOURS);
        List<TelemetryRecord> records = new ArrayList<>();
        for (AvlRecord record : ScenarioGenerator.generate(Scenario.IGNITION_CYCLES, TrackerModel.FMC150,
                Route.classpath("harare-mutare"), start, 30, 5)) {
            records.add(AvlRecordAdapter.toRecord(imei, record, Instant.now(), TelemetryRecord.Source.OWN_GATEWAY, null));
        }
        return records;
    }

    private long number(String sql, long deviceId) {
        return systemDb.jdbc().sql(sql).param(1, deviceId).query(Long.class).optional().orElse(-1L);
    }

    private boolean caughtUp(long deviceId) {
        return number("SELECT last_processed_seq FROM device_state WHERE device_id = ?", deviceId)
                == number("SELECT max(ingest_seq) FROM position WHERE device_id = ?", deviceId);
    }

    @Test
    void newPositionsAreProcessedWithoutBeingAsked() throws Exception {
        Tracker tracker = tracker();
        sink.ingest(threeTrips(tracker.imei()), null, null, null);
        await().atMost(Duration.ofSeconds(20)).until(() -> caughtUp(tracker.deviceId()));
        assertThat(number("SELECT count(*) FROM trip WHERE device_id = ?", tracker.deviceId())).isEqualTo(3);
        assertThat(number("SELECT count(*) FROM device_latest WHERE device_id = ? AND status = 'PARKED'", tracker.deviceId())).isEqualTo(1);
    }

    @Test
    void aLateBacklogIsRewoundOnceTheTrackerHasGoneQuiet() throws Exception {
        Tracker tracker = tracker();
        List<TelemetryRecord> records = threeTrips(tracker.imei());
        int half = records.size() / 2;
        sink.ingest(records.subList(half, records.size()), null, null, null);
        await().atMost(Duration.ofSeconds(20)).until(() -> caughtUp(tracker.deviceId()));

        // The first half of the day arrives afterwards. The rewind waits three seconds for more, then runs.
        Instant arrived = Instant.now();
        sink.ingest(records.subList(0, half), null, null, null);
        await().atMost(Duration.ofSeconds(30)).until(() -> caughtUp(tracker.deviceId()));
        assertThat(Duration.between(arrived, Instant.now())).as("not before the tracker was quiet").isGreaterThan(Duration.ofSeconds(2));
        assertThat(number("SELECT rewinds FROM device_state WHERE device_id = ?", tracker.deviceId())).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM trip WHERE device_id = ? AND status = 'CLOSED'", tracker.deviceId())).isEqualTo(3);
    }

    @Test
    void theSweepFindsWorkThatNothingAnnounced() throws Exception {
        Tracker tracker = tracker();
        sink.ingest(threeTrips(tracker.imei()), null, null, null);
        await().atMost(Duration.ofSeconds(20)).until(() -> caughtUp(tracker.deviceId()));
        assertThat(scheduler.outstanding()).doesNotContain(tracker.deviceId());

        // A request written without telling the scheduler, as if the server had restarted right after it.
        systemDb.jdbc().sql("INSERT INTO processing_request (device_id, from_time, reason) VALUES (?, NULL, 'test')")
                .param(1, tracker.deviceId()).update();
        assertThat(scheduler.outstanding()).contains(tracker.deviceId());
        scheduler.sweep();
        await().atMost(Duration.ofSeconds(20)).until(() ->
                number("SELECT count(*) FROM processing_request WHERE device_id = ?", tracker.deviceId()) == 0);
        assertThat(number("SELECT rewinds FROM device_state WHERE device_id = ?", tracker.deviceId())).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM trip WHERE device_id = ?", tracker.deviceId())).isEqualTo(3);
    }
}
