package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.gateway.TraccarClient;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * What the December 2026 audit found in ingest and in the tracker life cycle, each covered by a test
 * (progress.md, change log 2026-12-10).
 */
class IngestHardeningTest extends IntegrationTest {

    @Autowired
    private TelemetrySink sink;

    private record Fleet(TenantFixture tenant, long vehicleId, long deviceId, String imei) {
    }

    private long newVehicle(TenantFixture tenant) throws Exception {
        return body(perform(post("/api/v1/vehicles"), tenant.adminToken(), Map.of("regNo", "HD" + unique()))).get("id").asLong();
    }

    /** A tracker in stock, activated. */
    private long newTracker(String imei) throws Exception {
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        return device;
    }

    private JsonNode assign(long device, Map<String, Object> request) throws Exception {
        return body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platformToken(), request));
    }

    private int assignStatus(long device, Map<String, Object> request) throws Exception {
        return status(perform(post("/api/v1/platform/devices/" + device + "/assign"), platformToken(), request));
    }

    /** A client with one vehicle and one tracker on it since 30 days ago. */
    private Fleet fleet() throws Exception {
        TenantFixture tenant = newTenant("Hardening");
        long vehicle = newVehicle(tenant);
        String imei = newImei();
        long device = newTracker(imei);
        assign(device, Map.of("tenantId", tenant.tenantId(), "vehicleId", vehicle,
                "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString()));
        return new Fleet(tenant, vehicle, device, imei);
    }

    private static TelemetryRecord record(String imei, Instant time, Double lat, Map<String, Object> readings) {
        return new TelemetryRecord(imei, time, Instant.now(), lat, lat == null ? null : 31.0, 1400, 60, 90, 10, lat != null,
                0, 0, readings, TelemetryRecord.Source.OWN_GATEWAY, null);
    }

    private static TelemetryRecord record(String imei, Instant time) {
        return record(imei, time, -17.8, Map.of("ignition", true));
    }

    private TelemetrySink.Result ingest(TelemetryRecord... records) {
        return sink.ingest(List.of(records), null, null, null);
    }

    private long count(String sql, Object... params) {
        var statement = systemDb.jdbc().sql(sql);
        for (int i = 0; i < params.length; i++) {
            statement = statement.param(i + 1, params[i]);
        }
        return statement.query(Long.class).single();
    }

    private Map<String, Object> latest(long deviceId) {
        return systemDb.jdbc().sql("""
                        SELECT tenant_id, device_time, fix_time, lat, ignition, readings::text AS readings
                        FROM device_latest WHERE device_id = ?""")
                .param(1, deviceId).query().singleRow();
    }

    private static Instant instant(Object timestamp) {
        return ((java.sql.Timestamp) timestamp).toInstant();
    }

    // ---------------------------------------------------------------------------------------------------- ingest

    /** One call with many records must leave the live row as record-by-record ingest would. */
    @Test
    void theLiveRowKeepsTheLastFixAndOnlyNewerReadings() throws Exception {
        Fleet fleet = fleet();
        Instant t0 = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        ingest(record(fleet.imei(), t0.plusSeconds(600), -17.8, Map.of("ignition", true, "overspeed_kmh", 80)));

        // A recovered batch: one record older than the live row, a fix, then a newer record without a fix.
        ingest(record(fleet.imei(), t0.plusSeconds(300), -17.5, Map.of("overspeed_kmh", 112, "only_in_the_old_record", 1)),
                record(fleet.imei(), t0.plusSeconds(660), -18.1, Map.of("ignition", true)),
                record(fleet.imei(), t0.plusSeconds(720), null, Map.of("ignition", false)));

        Map<String, Object> row = latest(fleet.deviceId());
        assertThat(instant(row.get("device_time"))).isEqualTo(t0.plusSeconds(720));
        assertThat(((Number) row.get("lat")).doubleValue()).as("the last fix in the batch, not the one from before it").isEqualTo(-18.1);
        assertThat(instant(row.get("fix_time"))).isEqualTo(t0.plusSeconds(660));
        assertThat(row.get("ignition")).isEqualTo(false);
        JsonNode readings = json.readTree((String) row.get("readings"));
        assertThat(readings.get("overspeed_kmh").asInt()).as("an older record must not overwrite a newer value").isEqualTo(80);
        assertThat(readings.has("only_in_the_old_record")).isFalse();
        // The readings-seen list does cover the old record: it lists everything the tracker ever sent.
        assertThat(count("SELECT count(*) FROM device_io_seen WHERE device_id = ? AND semantic_key = 'only_in_the_old_record'",
                fleet.deviceId())).isEqualTo(1);
    }

    @Test
    void quarantineKeepsEachBadRecordOnce() throws Exception {
        String unknown = newImei();
        Instant time = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        TelemetryRecord bad = new TelemetryRecord(unknown, time, time, -17.8, 31.0, 1400, 60, 90, 10, true, 0, 0,
                Map.of("ignition", true), TelemetryRecord.Source.TRACCAR_TAILER, "traccar:77");
        for (int i = 0; i < 3; i++) {
            assertThat(ingest(bad).quarantined()).isEqualTo(1);
        }
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ?", unknown)).isEqualTo(1);
        // The same record from the other feeder, or resent by the tracker (a new id in Traccar): still once.
        ingest(bad.withSource(TelemetryRecord.Source.TRACCAR, "traccar:78"));
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ?", unknown)).isEqualTo(1);
        // Another record is another row.
        ingest(new TelemetryRecord(unknown, time.plusSeconds(30), time, -17.8, 31.0, 1400, 60, 90, 10, true, 0, 0,
                Map.of("ignition", true), TelemetryRecord.Source.TRACCAR_TAILER, "traccar:79"));
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ?", unknown)).isEqualTo(2);
    }

    /** A value the database refuses must cost that one record, not the call (and not everything behind it). */
    @Test
    void aRecordTheDatabaseRefusesIsQuarantinedAndTheRestIsStored() throws Exception {
        Fleet fleet = fleet();
        Instant t0 = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        try (Connection owner = DriverManager.getConnection(TestDatabase.url("ift"), "ift_owner", TestDatabase.OWNER_PASSWORD);
             Statement statement = owner.createStatement()) {
            statement.execute("""
                    CREATE FUNCTION test_refuse_altitude() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.altitude_m = 4242 THEN
                            RAISE EXCEPTION 'value refused by the test' USING ERRCODE = '22003';
                        END IF;
                        RETURN NEW;
                    END $$""");
            statement.execute("CREATE TRIGGER test_refuse_altitude BEFORE INSERT ON position FOR EACH ROW EXECUTE FUNCTION test_refuse_altitude()");
            try {
                TelemetryRecord refused = new TelemetryRecord(fleet.imei(), t0.plusSeconds(2), Instant.now(), -17.8, 31.0, 4242,
                        60, 90, 10, true, 0, 0, Map.of(), TelemetryRecord.Source.OWN_GATEWAY, null);
                TelemetrySink.Result result = sink.ingest(
                        List.of(record(fleet.imei(), t0.plusSeconds(1)), refused, record(fleet.imei(), t0.plusSeconds(3))),
                        fleet.imei(), Map.of("packet", "three records"), "OWN_GATEWAY");
                assertThat(result.inserted()).isEqualTo(2);
                assertThat(result.quarantined()).isEqualTo(1);
            } finally {
                statement.execute("DROP TRIGGER test_refuse_altitude ON position");
                statement.execute("DROP FUNCTION test_refuse_altitude()");
            }
        }
        assertThat(count("SELECT count(*) FROM position WHERE device_id = ?", fleet.deviceId())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ? AND reason = 'NOT_STORABLE'", fleet.imei())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ingest_raw WHERE imei = ?", fleet.imei())).as("the raw message, once").isEqualTo(1);
    }

    /** PostgreSQL refuses the NUL character in text; a tracker's VIN field can carry it. */
    @Test
    void textWithNulCharactersIsStoredWithoutThem() throws Exception {
        Fleet fleet = fleet();
        Instant time = Instant.now().minusSeconds(900).truncatedTo(ChronoUnit.SECONDS);
        assertThat(ingest(record(fleet.imei(), time, -17.8, Map.of("vin", "WDB\u0000123\u0000"))).inserted()).isEqualTo(1);
        assertThat(systemDb.jdbc().sql("SELECT readings->>'vin' FROM position WHERE device_id = ?").param(1, fleet.deviceId())
                .query(String.class).single()).isEqualTo("WDB123");

        // The same through the forward endpoint, raw message included, and in a payload that is quarantined.
        String body = """
                {"position":{"id":5,"deviceTime":"%s","serverTime":"%s","valid":true,"latitude":-17.8,"longitude":31.0,
                 "altitude":1400,"speed":10,"course":90,"attributes":{"vin":"WDB\\u0000456","sat":9}},
                 "device":{"uniqueId":"%s"}}""".formatted(time.plusSeconds(1), Instant.now(), fleet.imei());
        var request = post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                .header(TraccarForwardController.SECRET_HEADER, TestDatabase.INGEST_SECRET);
        assertThat(body(mvc.perform(request.content(body)).andReturn()).get("inserted").asInt()).isEqualTo(1);
        String unknown = newImei();
        assertThat(status(mvc.perform(post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                .header(TraccarForwardController.SECRET_HEADER, TestDatabase.INGEST_SECRET)
                .content(body.replace(fleet.imei(), unknown))).andReturn())).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ?", unknown)).isEqualTo(1);
    }

    @Test
    void valuesAreCutToWhatAPositionCanHold() throws Exception {
        Fleet fleet = fleet();
        Instant time = Instant.now().minusSeconds(900).truncatedTo(ChronoUnit.SECONDS);
        Map<String, Object> many = new HashMap<>();
        for (int i = 0; i < 5000; i++) {
            many.put("io_" + i, i);
        }
        // Angle 65,535, 300 satellites, latitude 214 degrees, an absurd speed, thousands of readings.
        TelemetryRecord wild = new TelemetryRecord(fleet.imei(), time, Instant.now(), 214.7, 31.0, 1400, Double.NaN, 65535, 300,
                true, 0, 9999, many, TelemetryRecord.Source.OWN_GATEWAY, null);
        assertThat(ingest(wild).inserted()).isEqualTo(1);
        Map<String, Object> row = systemDb.jdbc().sql("""
                        SELECT lat, lon, fix_valid, speed_kmh, course, satellites,
                               (SELECT count(*) FROM jsonb_object_keys(readings)) AS keys
                        FROM position WHERE device_id = ?""")
                .param(1, fleet.deviceId()).query().singleRow();
        assertThat(row.get("lat")).isNull();
        assertThat(row.get("lon")).isNull();
        assertThat(row.get("fix_valid")).isEqualTo(false);
        assertThat(((Number) row.get("speed_kmh")).doubleValue()).isZero();
        assertThat(((Number) row.get("course")).intValue()).isEqualTo(65535 % 360);
        assertThat(((Number) row.get("satellites")).intValue()).isEqualTo(255);
        assertThat(((Number) row.get("keys")).intValue()).isEqualTo(TelemetrySink.MAX_READINGS + 1);
        assertThat(count("SELECT count(*) FROM device_io_seen WHERE device_id = ?", fleet.deviceId()))
                .isEqualTo(TelemetrySink.MAX_READINGS + 1);
    }

    /** A record dated ahead would hold the live position, which only moves forward, until real time caught up. */
    @Test
    void recordsDatedAheadAreQuarantined() throws Exception {
        Fleet fleet = fleet();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        assertThat(ingest(record(fleet.imei(), now.plus(20, ChronoUnit.HOURS))).quarantined()).isEqualTo(1);
        assertThat(ingest(record(fleet.imei(), now.plus(11, ChronoUnit.MINUTES))).quarantined()).isEqualTo(1);
        assertThat(ingest(record(fleet.imei(), now.plus(2, ChronoUnit.MINUTES))).inserted()).as("a clock a little ahead").isEqualTo(1);
        assertThat(ingest(record(fleet.imei(), now.minusSeconds(5))).inserted()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ? AND reason = 'BAD_TIMESTAMP'", fleet.imei())).isEqualTo(2);
    }

    // ------------------------------------------------------------------------------------------- life cycle

    /**
     * A tracker is moved to another client while its records are arriving. No record from the handover onwards may
     * stay with the old client, and the live rows must belong to the new one.
     */
    @Test
    void reassigningWhileRecordsArriveNeverLeavesAnyWithTheOldClient() throws Exception {
        for (int round = 0; round < 4; round++) {
            Fleet fleet = fleet();
            TenantFixture next = newTenant("Next");
            Instant handover = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
            int records = 240;
            CompletableFuture<Void> arriving = CompletableFuture.runAsync(() -> {
                for (int i = 0; i < records; i += 3) {
                    // Sometimes one record per call (the forwarder), sometimes several (the tailer).
                    ingest(record(fleet.imei(), handover.plusSeconds(i + 1), -17.8, Map.of("ignition", true, "odometer_m", i)));
                    ingest(record(fleet.imei(), handover.plusSeconds(i + 2), -17.8, Map.of("ignition", true, "odometer_m", i)),
                            record(fleet.imei(), handover.plusSeconds(i + 3), -17.8, Map.of("ignition", true, "odometer_m", i)));
                }
            });
            Thread.sleep(40 + 60L * round);
            assign(fleet.deviceId(), Map.of("tenantId", next.tenantId(), "effectiveFrom", handover.toString()));
            arriving.get();

            assertThat(count("SELECT count(*) FROM position WHERE device_id = ?", fleet.deviceId())).isEqualTo(records);
            assertThat(count("SELECT count(*) FROM position WHERE device_id = ? AND tenant_id <> ?", fleet.deviceId(), next.tenantId()))
                    .as("positions left with the old client (round %d)", round).isZero();
            assertThat(((Number) latest(fleet.deviceId()).get("tenant_id")).longValue()).isEqualTo(next.tenantId());
            assertThat(instant(latest(fleet.deviceId()).get("device_time"))).isEqualTo(handover.plusSeconds(records));
            assertThat(count("SELECT count(*) FROM device_io_seen WHERE device_id = ? AND tenant_id <> ?", fleet.deviceId(), next.tenantId()))
                    .as("readings-seen rows left with the old client").isZero();
            assertThat(body(perform(get("/api/v1/devices"), fleet.tenant().adminToken()))).isEmpty();
        }
    }

    @Test
    void assignMovesTheLivePositionAtOnceAndCanBeRepeated() throws Exception {
        Fleet fleet = fleet();
        TenantFixture next = newTenant("Next");
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        ingest(record(fleet.imei(), now.minus(3, ChronoUnit.HOURS)), record(fleet.imei(), now.minus(1, ChronoUnit.HOURS)));
        Map<String, Object> request = Map.of("tenantId", next.tenantId(), "effectiveFrom", now.minus(2, ChronoUnit.HOURS).toString());

        assign(fleet.deviceId(), request);

        // The tracker is parked: no new record comes, yet the new client sees where it is.
        Map<String, Object> row = latest(fleet.deviceId());
        assertThat(((Number) row.get("tenant_id")).longValue()).isEqualTo(next.tenantId());
        assertThat(instant(row.get("device_time"))).isEqualTo(now.minus(1, ChronoUnit.HOURS));
        assertThat(row.get("lat")).isNotNull();
        // A late record from before what is shown does not move the live position back.
        ingest(record(fleet.imei(), now.minus(90, ChronoUnit.MINUTES)));
        assertThat(instant(latest(fleet.deviceId()).get("device_time"))).isEqualTo(now.minus(1, ChronoUnit.HOURS));

        // The same request again (a retry after a lost answer), with and without the time: nothing changes.
        assign(fleet.deviceId(), request);
        assign(fleet.deviceId(), Map.of("tenantId", next.tenantId()));
        assertThat(body(perform(get("/api/v1/platform/devices/" + fleet.deviceId() + "/assignments"), platformToken()))).hasSize(3);
        assertThat(latest(fleet.deviceId()).get("lat")).isNotNull();
    }

    @Test
    void twoTrackersCannotBeOnOneVehicleOverTheSamePeriod() throws Exception {
        Fleet fleet = fleet();
        long replacement = newTracker(newImei());
        long tenant = fleet.tenant().tenantId();
        assertThat(assignStatus(replacement, Map.of("tenantId", tenant, "vehicleId", fleet.vehicleId()))).isEqualTo(409);

        // The first tracker comes off the vehicle now; the replacement cannot be backdated into its time there.
        assign(fleet.deviceId(), Map.of("tenantId", tenant));
        assertThat(assignStatus(replacement, Map.of("tenantId", tenant, "vehicleId", fleet.vehicleId(),
                "effectiveFrom", Instant.now().minus(5, ChronoUnit.DAYS).toString()))).isEqualTo(409);
        assertThat(assignStatus(replacement, Map.of("tenantId", tenant, "vehicleId", fleet.vehicleId()))).isEqualTo(200);

        // And the database refuses it whatever the application does.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> systemDb.jdbc().sql("""
                        INSERT INTO device_assignment (device_id, tenant_id, vehicle_id, valid_from, valid_to)
                        VALUES (?, ?, ?, now() - interval '3 days', now() - interval '2 days')""")
                .param(1, replacement).param(2, tenant).param(3, fleet.vehicleId()).update())
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void backdatingFurtherThanNinetyDaysMustBeConfirmed() throws Exception {
        TenantFixture tenant = newTenant("Backdate");
        long device = newTracker(newImei());
        Map<String, Object> slip = Map.of("tenantId", tenant.tenantId(), "effectiveFrom", "2016-12-10T08:00:00Z");
        assertThat(assignStatus(device, slip)).isEqualTo(400);
        Map<String, Object> meant = new HashMap<>(slip);
        meant.put("confirmLongBackdate", true);
        assertThat(assignStatus(device, meant)).isEqualTo(200);
    }

    /** Records from before a tracker was retired that arrive afterwards (a backlog, the tailer) are still the client's. */
    @Test
    void lateRecordsOfARetiredTrackerAreStored() throws Exception {
        Fleet fleet = fleet();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        ingest(record(fleet.imei(), now.minus(2, ChronoUnit.HOURS)));
        body(perform(post("/api/v1/platform/devices/" + fleet.deviceId() + "/retire"), platformToken()));
        assertThat(count("SELECT count(*) FROM device_latest WHERE device_id = ?", fleet.deviceId())).isZero();

        assertThat(ingest(record(fleet.imei(), now.minus(1, ChronoUnit.HOURS))).inserted()).as("the end of the last trip").isEqualTo(1);
        assertThat(ingest(record(fleet.imei(), Instant.now().plusSeconds(5))).quarantined()).as("after retirement").isEqualTo(1);

        assertThat(count("SELECT count(*) FROM position WHERE device_id = ? AND tenant_id = ?", fleet.deviceId(), fleet.tenant().tenantId()))
                .isEqualTo(2);
        assertThat(count("SELECT count(*) FROM position_quarantine WHERE imei = ? AND reason = 'NO_ASSIGNMENT'", fleet.imei())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM device_latest WHERE device_id = ?", fleet.deviceId()))
                .as("a retired tracker has no live position").isZero();
        assertThat(count("SELECT count(*) FROM device_io_seen WHERE device_id = ?", fleet.deviceId())).isZero();
    }

    @Test
    void activatingAndRetiringDoNotDependOnTheGatewayBeingUp() throws Exception {
        String platform = platformToken();
        String imei = newImei();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC920"))).get("id").asLong();
        TraccarClient.TraccarException down = new TraccarClient.TraccarException("Traccar unreachable", null);

        // Gateway down: the registry still changes, and the sync job brings Traccar into line later.
        when(traccar.ensureRegistered(anyString(), anyString())).thenThrow(down);
        assertThat(status(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform))).isEqualTo(502);
        assertThat(body(perform(get("/api/v1/platform/devices/" + device), platform)).get("status").asText()).isEqualTo("ACTIVE");
        doThrow(down).when(traccar).disable(anyString());
        assertThat(body(perform(post("/api/v1/platform/devices/" + device + "/retire"), platform)).get("status").asText()).isEqualTo("RETIRED");
        assertThat(status(perform(post("/api/v1/platform/devices/" + device + "/retire"), platform))).as("again").isEqualTo(200);

        // Retirement is not a dead end, and the messages say what to do.
        assertThat(status(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform))).isEqualTo(409);
        var again = perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC920"));
        assertThat(status(again)).isEqualTo(409);
        assertThat(again.getResponse().getContentAsString()).contains("reinstate");
        JsonNode reinstated = body(perform(post("/api/v1/platform/devices/" + device + "/reinstate"), platform));
        assertThat(reinstated.get("status").asText()).isEqualTo("STOCK");
        assertThat(status(perform(post("/api/v1/platform/devices/" + device + "/reinstate"), platform))).isEqualTo(409);
        org.mockito.Mockito.reset(traccar);
        when(traccar.ensureRegistered(anyString(), anyString())).thenReturn(4243L);
        assertThat(body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform)).get("status").asText()).isEqualTo("ACTIVE");
        TenantFixture tenant = newTenant("Second life");
        assign(device, Map.of("tenantId", tenant.tenantId()));
        // Dated now, not a second ago: on a slow machine "a second ago" falls in the time the tracker was retired,
        // which no assignment covers.
        assertThat(ingest(record(imei, Instant.now())).inserted()).isEqualTo(1);

        assertThat(status(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", "000000000000000", "model", "FMC920"))))
                .as("fifteen zeros pass the check digit but are no IMEI").isEqualTo(400);
    }

    /** One tracker Traccar refuses must not stop the sync from putting the others right. */
    @Test
    void syncGoesOnPastATrackerTraccarRefuses() throws Exception {
        String refused = newImei();
        String missing = newImei();
        long refusedId = newTracker(refused);
        long missingId = newTracker(missing);
        when(traccar.listDevices()).thenReturn(List.of()); // Traccar restored empty: both are out of step
        when(traccar.ensureRegistered(org.mockito.ArgumentMatchers.eq(refused), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new TraccarClient.TraccarException("Traccar refused the device", null));
        when(traccar.ensureRegistered(org.mockito.ArgumentMatchers.eq(missing), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(777L);

        var summary = new com.intrafleettech.gateway.TraccarSync(systemDb, traccar).sync();

        assertThat(summary.failed()).as("reported, so the next run tries again").isTrue();
        assertThat(summary.repaired()).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT traccar_device_id FROM device WHERE id = ?", missingId)).isEqualTo(777);
        assertThat(count("SELECT traccar_device_id FROM device WHERE id = ?", refusedId)).isEqualTo(4242);
    }

    @Test
    void aVehicleCannotBeArchivedWhileATrackerIsBeingFittedToIt() throws Exception {
        Fleet fleet = fleet();
        // Many attempts at the same moment: whichever wins, the vehicle must never end up archived with a tracker on it.
        for (int round = 0; round < 5; round++) {
            long vehicle = newVehicle(fleet.tenant());
            long tracker = newTracker(newImei());
            List<CompletableFuture<Integer>> both = new ArrayList<>();
            both.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return assignStatus(tracker, Map.of("tenantId", fleet.tenant().tenantId(), "vehicleId", vehicle));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            both.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return status(perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .delete("/api/v1/vehicles/" + vehicle), fleet.tenant().adminToken()));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            both.forEach(CompletableFuture::join);
            assertThat(count("""
                    SELECT count(*) FROM vehicle v JOIN device d ON d.vehicle_id = v.id
                    WHERE v.id = ? AND v.archived_at IS NOT NULL AND d.status <> 'RETIRED'""", vehicle))
                    .as("archived vehicles with a tracker fitted").isZero();
        }
    }
}
