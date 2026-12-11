package com.intrafleettech.support;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.ingest.AvlRecordAdapter;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.ingest.TelemetrySink;
import com.intrafleettech.processing.DeviceProcessor;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** A client with a tracker on a vehicle, positions put in through the sink, and the processor run by hand. */
public abstract class FleetTestSupport extends IntegrationTest {

    protected static final Route ROUTE = Route.classpath("harare-mutare");

    @Autowired
    protected TelemetrySink sink;
    @Autowired
    protected DeviceProcessor processor;

    protected record Fleet(TenantFixture tenant, long vehicleId, long deviceId, String imei, String regNo) {
    }

    /** A tracker on a new vehicle of the client, assigned since 30 days ago. */
    protected Fleet fleet(TenantFixture tenant, Map<String, Object> vehicle) throws Exception {
        Map<String, Object> request = new HashMap<>(vehicle);
        String regNo = (String) request.computeIfAbsent("regNo", key -> "FT" + unique());
        long vehicleId = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), request)).get("id").asLong();
        String imei = newImei();
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC150")))
                .get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform, Map.of(
                "tenantId", tenant.tenantId(), "vehicleId", vehicleId,
                "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        return new Fleet(tenant, vehicleId, device, imei, regNo.toUpperCase());
    }

    protected Fleet fleet(TenantFixture tenant) throws Exception {
        return fleet(tenant, Map.of());
    }

    /** Yesterday at the given hour, UTC. */
    protected static Instant yesterday(int hour) {
        return Instant.now().truncatedTo(ChronoUnit.DAYS).minus(1, ChronoUnit.DAYS).plus(hour, ChronoUnit.HOURS);
    }

    protected static List<TelemetryRecord> scenario(Scenario scenario, String imei, Instant start, long seed) {
        List<TelemetryRecord> records = new ArrayList<>();
        for (AvlRecord record : ScenarioGenerator.generate(scenario, TrackerModel.FMC150, ROUTE, start, 30, seed)) {
            records.add(AvlRecordAdapter.toRecord(imei, record, Instant.now(), TelemetryRecord.Source.OWN_GATEWAY, null));
        }
        return records;
    }

    /** A working day: three short trips in the morning, a long run with an overspeed, a run with a driver change. */
    protected static List<TelemetryRecord> day(String imei) {
        List<TelemetryRecord> records = new ArrayList<>();
        records.addAll(scenario(Scenario.IGNITION_CYCLES, imei, yesterday(5), 11));
        records.addAll(scenario(Scenario.OVERSPEED, imei, yesterday(8), 12));
        records.addAll(scenario(Scenario.DRIVER_TAGS, imei, yesterday(14), 13));
        return records;
    }

    /** One record with a fix at the given place. */
    protected static TelemetryRecord at(String imei, Instant time, double lat, double lon, boolean ignition, double kmh) {
        return new TelemetryRecord(imei, time, Instant.now(), lat, lon, 1400, kmh, 0, 9, true, 0, 0,
                Map.of("ignition", ignition, "movement", kmh > 0), TelemetryRecord.Source.OWN_GATEWAY, null);
    }

    protected void ingest(List<TelemetryRecord> records) {
        sink.ingest(records, null, null, null);
    }

    protected DeviceProcessor.Result process(long deviceId) {
        return processor.process(deviceId, true);
    }

    protected long count(String sql, Object... params) {
        var statement = systemDb.jdbc().sql(sql);
        for (int i = 0; i < params.length; i++) {
            statement = statement.param(i + 1, params[i]);
        }
        return statement.query(Long.class).single();
    }
}
