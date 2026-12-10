package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.simulator.GoldenRecord;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** The sink and the Traccar forward endpoint (P2-5, P2-6), with the simulator as the data source. */
class IngestTest extends IntegrationTest {

    @Autowired
    private TelemetrySink sink;

    private record Fleet(TenantFixture tenant, long vehicleId, long deviceId, String imei) {
    }

    private Fleet fleet() throws Exception {
        TenantFixture tenant = newTenant("Ingest");
        long vehicle = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), Map.of("regNo", "ING" + unique()))).get("id").asLong();
        String imei = newImei();
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform,
                Map.of("tenantId", tenant.tenantId(), "vehicleId", vehicle, "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        return new Fleet(tenant, vehicle, device, imei);
    }

    private ObjectNode traccarPayload(String imei, Instant time, double knots) {
        ObjectNode payload = json.createObjectNode();
        ObjectNode position = payload.putObject("position");
        position.put("id", unique());
        position.put("deviceTime", time.toString());
        position.put("serverTime", Instant.now().toString());
        position.put("valid", true);
        position.put("latitude", -17.8292);
        position.put("longitude", 31.0522);
        position.put("altitude", 1490.0);
        position.put("speed", knots);
        position.put("course", 90.0);
        ObjectNode attributes = position.putObject("attributes");
        attributes.put("sat", 9);
        attributes.put("priority", 0);
        attributes.put("event", 0);
        attributes.put("ignition", true);
        attributes.put("power", 27.6);
        attributes.put("odometer", 1000);
        payload.putObject("device").put("uniqueId", imei).put("name", imei);
        return payload;
    }

    private MvcResult forward(Object payload, String secret) throws Exception {
        var request = post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                .content(payload instanceof String s ? s : json.writeValueAsString(payload));
        if (secret != null) {
            request.header(TraccarForwardController.SECRET_HEADER, secret);
        }
        return mvc.perform(request).andReturn();
    }

    private long positions(long deviceId) {
        return systemDb.jdbc().sql("SELECT count(*) FROM position WHERE device_id = :d").param("d", deviceId).query(Long.class).single();
    }

    private long quarantined(String imei, String reason) {
        return systemDb.jdbc().sql("SELECT count(*) FROM position_quarantine WHERE imei = :i AND reason = :r")
                .param("i", imei).param("r", reason).query(Long.class).single();
    }

    @Test
    void forwardedPositionIsStoredOnceAndVisibleToItsClientOnly() throws Exception {
        Fleet fleet = fleet();
        Instant time = Instant.now().minusSeconds(120).truncatedTo(ChronoUnit.SECONDS);
        ObjectNode payload = traccarPayload(fleet.imei(), time, 50 / 1.852);

        JsonNode first = body(forward(payload, TestDatabase.INGEST_SECRET));
        assertThat(first.get("inserted").asInt()).isEqualTo(1);
        JsonNode again = body(forward(payload, TestDatabase.INGEST_SECRET));
        assertThat(again.get("duplicates").asInt()).isEqualTo(1);
        assertThat(positions(fleet.deviceId())).isEqualTo(1);

        var row = systemDb.jdbc().sql("""
                        SELECT tenant_id, vehicle_id, speed_kmh, ignition, odometer_m, ext_voltage_mv, readings::text AS readings
                        FROM position WHERE device_id = :d""")
                .param("d", fleet.deviceId()).query().singleRow();
        assertThat(((Number) row.get("tenant_id")).longValue()).isEqualTo(fleet.tenant().tenantId());
        assertThat(((Number) row.get("vehicle_id")).longValue()).isEqualTo(fleet.vehicleId());
        assertThat(((Number) row.get("speed_kmh")).doubleValue()).isEqualTo(50.0);
        assertThat(row.get("ignition")).isEqualTo(true);
        assertThat(((Number) row.get("odometer_m")).longValue()).isEqualTo(1000);
        assertThat(((Number) row.get("ext_voltage_mv")).intValue()).isEqualTo(27600);

        var latest = systemDb.jdbc().sql("SELECT lat, lon, device_time FROM device_latest WHERE device_id = :d")
                .param("d", fleet.deviceId()).query().singleRow();
        assertThat(((Number) latest.get("lat")).doubleValue()).isEqualTo(-17.8292);
        assertThat(systemDb.jdbc().sql("SELECT count(*) FROM ingest_raw WHERE imei = :i").param("i", fleet.imei())
                .query(Long.class).single()).isEqualTo(2);
        assertThat(systemDb.jdbc().sql("SELECT last_seen FROM device WHERE id = :d").param("d", fleet.deviceId())
                .query(OffsetDateTime.class).single().toInstant()).isEqualTo(time);
        // The client sees its tracker's last contact; another client sees nothing.
        JsonNode devices = body(perform(get("/api/v1/devices"), fleet.tenant().adminToken()));
        assertThat(devices).hasSize(1);
        assertThat(devices.get(0).get("lastSeen").isNull()).isFalse();
        assertThat(body(perform(get("/api/v1/devices"), newTenant("Other").adminToken()))).isEmpty();
    }

    @Test
    void forwardEndpointChecksTheSharedSecret() throws Exception {
        Fleet fleet = fleet();
        ObjectNode payload = traccarPayload(fleet.imei(), Instant.now().minusSeconds(60), 0);
        assertThat(status(forward(payload, null))).isEqualTo(401);
        assertThat(status(forward(payload, "wrong-secret-wrong-secret-wrong-secret"))).isEqualTo(401);
        // Larger than any position: refused, with the right secret (413) and without it (401, body unread).
        String huge = "{\"pad\":\"" + "x".repeat(TraccarForwardController.MAX_BODY_BYTES) + "\"}";
        assertThat(status(forward(huge, TestDatabase.INGEST_SECRET))).isEqualTo(413);
        assertThat(status(forward(huge, null))).isEqualTo(401);
        assertThat(positions(fleet.deviceId())).isZero();
    }

    @Test
    void badDataIsQuarantinedNotRefused() throws Exception {
        Fleet fleet = fleet();
        String unknownImei = newImei();
        assertThat(status(forward(traccarPayload(unknownImei, Instant.now().minusSeconds(60), 0), TestDatabase.INGEST_SECRET))).isEqualTo(200);
        assertThat(quarantined(unknownImei, "UNKNOWN_IMEI")).isEqualTo(1);

        assertThat(status(forward(traccarPayload(fleet.imei(), Instant.parse("2019-06-01T00:00:00Z"), 0), TestDatabase.INGEST_SECRET))).isEqualTo(200);
        assertThat(status(forward(traccarPayload(fleet.imei(), Instant.now().plus(3, ChronoUnit.DAYS), 0), TestDatabase.INGEST_SECRET))).isEqualTo(200);
        assertThat(quarantined(fleet.imei(), "BAD_TIMESTAMP")).isEqualTo(2);

        ObjectNode noTime = traccarPayload(fleet.imei(), Instant.now(), 0);
        ((ObjectNode) noTime.get("position")).remove("deviceTime");
        assertThat(status(forward(noTime, TestDatabase.INGEST_SECRET))).isEqualTo(200);
        assertThat(status(forward("{not json", TestDatabase.INGEST_SECRET))).isEqualTo(200);
        assertThat(quarantined(fleet.imei(), "MALFORMED")).isEqualTo(1);
        assertThat(positions(fleet.deviceId())).isZero();
    }

    @Test
    void stockTrackerRecordsAreQuarantined() throws Exception {
        String imei = newImei();
        body(perform(post("/api/v1/platform/devices"), platformToken(), Map.of("imei", imei, "model", "FMC920")));
        forward(traccarPayload(imei, Instant.now().minusSeconds(60), 0), TestDatabase.INGEST_SECRET);
        assertThat(quarantined(imei, "DEVICE_NOT_ACTIVE")).isEqualTo(1);
    }

    /** A late backlog keeps the client that owned the tracker at the time, and never moves the live position back. */
    @Test
    void recordsBelongToTheClientAssignedAtTheirDeviceTime() throws Exception {
        Fleet fleet = fleet();
        TenantFixture second = newTenant("Second");
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant handover = now.minus(2, ChronoUnit.HOURS);

        sink.ingest(List.of(record(fleet.imei(), now.minus(3, ChronoUnit.HOURS))), null, null, null);
        body(perform(post("/api/v1/platform/devices/" + fleet.deviceId() + "/assign"), platformToken(),
                Map.of("tenantId", second.tenantId(), "effectiveFrom", handover.toString())));
        sink.ingest(List.of(record(fleet.imei(), now.minus(1, ChronoUnit.HOURS))), null, null, null);
        // Backlog from before the handover arrives late.
        sink.ingest(List.of(record(fleet.imei(), now.minus(150, ChronoUnit.MINUTES))), null, null, null);

        List<Long> owners = systemDb.jdbc().sql("SELECT tenant_id FROM position WHERE device_id = :d ORDER BY device_time")
                .param("d", fleet.deviceId()).query(Long.class).list();
        long first = fleet.tenant().tenantId();
        assertThat(owners).containsExactly(first, first, second.tenantId());
        var latest = systemDb.jdbc().sql("SELECT tenant_id, device_time FROM device_latest WHERE device_id = :d")
                .param("d", fleet.deviceId()).query().singleRow();
        assertThat(((Number) latest.get("tenant_id")).longValue()).isEqualTo(second.tenantId());
        assertThat(((java.sql.Timestamp) latest.get("device_time")).toInstant()).isEqualTo(now.minus(1, ChronoUnit.HOURS));
        assertThat(body(perform(get("/api/v1/devices"), fleet.tenant().adminToken()))).isEmpty();
        assertThat(body(perform(get("/api/v1/devices"), second.adminToken()))).hasSize(1);

        // Reassigning with an earlier start than the current assignment is refused.
        assertThat(status(perform(post("/api/v1/platform/devices/" + fleet.deviceId() + "/assign"), platformToken(),
                Map.of("tenantId", first, "effectiveFrom", now.minus(5, ChronoUnit.HOURS).toString())))).isEqualTo(409);
    }

    /** A simulated journey with every fifth packet sent twice: each record stored exactly once, in device-time order. */
    @Test
    void simulatedJourneyWithDuplicates() throws Exception {
        Fleet fleet = fleet();
        Instant start = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        List<AvlRecord> journey = ScenarioGenerator.generate(Scenario.OVERSPEED, TrackerModel.FMC150,
                Route.classpath("harare-mutare"), start, 30, 7);
        List<TelemetryRecord> records = new ArrayList<>();
        Set<String> uniqueKeys = new HashSet<>();
        for (AvlRecord avl : journey) {
            TelemetryRecord r = AvlRecordAdapter.toRecord(fleet.imei(), avl, Instant.now(), TelemetryRecord.Source.OWN_GATEWAY, null);
            records.add(r);
            uniqueKeys.add(r.deviceTime() + "/" + r.eventIoId());
        }
        int inserted = 0;
        for (int i = 0; i < records.size(); i += 50) {
            List<TelemetryRecord> packet = records.subList(i, Math.min(records.size(), i + 50));
            inserted += sink.ingest(packet, null, null, null).inserted();
            if ((i / 50) % 5 == 0) {
                assertThat(sink.ingest(packet, null, null, null).inserted()).isZero();
            }
        }
        assertThat(inserted).isEqualTo(uniqueKeys.size());
        assertThat(positions(fleet.deviceId())).isEqualTo(uniqueKeys.size());
        long overspeedEvents = systemDb.jdbc().sql("SELECT count(*) FROM position WHERE device_id = :d AND event_io_id = 255")
                .param("d", fleet.deviceId()).query(Long.class).single();
        assertThat(overspeedEvents).isPositive();
        assertThat(systemDb.jdbc().sql("SELECT count(*) FROM device_io_seen WHERE device_id = :d AND semantic_key = 'can_rpm'")
                .param("d", fleet.deviceId()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void goldenRecordThroughTheSink() throws Exception {
        Fleet fleet = fleet();
        Instant time = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS);
        TelemetryRecord record = AvlRecordAdapter.toRecord(fleet.imei(), GoldenRecord.allPilotReadings(time), Instant.now(),
                TelemetryRecord.Source.OWN_GATEWAY, null);
        assertThat(sink.ingest(List.of(record), null, null, null).inserted()).isEqualTo(1);
        JsonNode stored = json.readTree(systemDb.jdbc().sql("SELECT readings::text FROM position WHERE device_id = :d")
                .param("d", fleet.deviceId()).query(String.class).single());
        GoldenExpectations.READINGS.forEach((key, expected) -> {
            JsonNode value = stored.get(key);
            assertThat(value).as(key).isNotNull();
            Object actual = value.isNumber() ? value.numberValue() : value.isBoolean() ? value.asBoolean() : value.asText();
            assertThat(GoldenExpectations.same(expected, actual)).as("%s: %s vs %s", key, expected, actual).isTrue();
        });
    }

    private static TelemetryRecord record(String imei, Instant time) {
        return new TelemetryRecord(imei, time, Instant.now(), -17.8, 31.0, 1400, 60, 90, 10, true, 0, 0,
                Map.of("ignition", true), TelemetryRecord.Source.OWN_GATEWAY, null);
    }

    @SuppressWarnings("unused")
    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
