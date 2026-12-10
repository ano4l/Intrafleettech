package com.intrafleettech.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.ingest.AvlRecordAdapter;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.ingest.TelemetrySink;
import com.intrafleettech.processing.DeviceProcessor;
import com.intrafleettech.processing.OfflineCheck;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import com.intrafleettech.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The read side the screens use (progress.md P4-1, P4-2, P4-6): the fleet as it is now, where a vehicle has been,
 * trips across the client with their paths, the live stream, and what staff need to set a client up.
 */
class FleetApiTest extends IntegrationTest {

    private static final Route ROUTE = Route.classpath("harare-mutare");

    @Autowired
    private TelemetrySink sink;
    @Autowired
    private DeviceProcessor processor;
    @Autowired
    private OfflineCheck offline;

    private record Fleet(TenantFixture tenant, long vehicleId, String regNo, long deviceId, String imei) {
    }

    /** A tracker of the given model on a new vehicle of the client, since 30 days ago. */
    private Fleet fleet(TenantFixture tenant, String model) throws Exception {
        JsonNode vehicle = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), Map.of("regNo", "FA" + unique())));
        String imei = newImei();
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", model))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform, Map.of(
                "tenantId", tenant.tenantId(), "vehicleId", vehicle.get("id").asLong(),
                "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        return new Fleet(tenant, vehicle.get("id").asLong(), vehicle.get("regNo").asText(), device, imei);
    }

    private static List<TelemetryRecord> scenario(Scenario scenario, String imei, Instant start, long seed) {
        List<TelemetryRecord> records = new ArrayList<>();
        for (AvlRecord record : ScenarioGenerator.generate(scenario, TrackerModel.FMC150, ROUTE, start, 30, seed)) {
            records.add(AvlRecordAdapter.toRecord(imei, record, Instant.now(), TelemetryRecord.Source.OWN_GATEWAY, null));
        }
        return records;
    }

    private static Instant yesterday(int hour) {
        return Instant.now().truncatedTo(ChronoUnit.DAYS).minus(1, ChronoUnit.DAYS).plus(hour, ChronoUnit.HOURS);
    }

    private static TelemetryRecord record(String imei, Instant time, boolean ignition, boolean moving, double kmh, double lat) {
        return new TelemetryRecord(imei, time, Instant.now(), lat, 31.05, 1400, kmh, 0, 9, true, 0, 0,
                Map.of("ignition", ignition, "movement", moving), TelemetryRecord.Source.OWN_GATEWAY, null);
    }

    private void ingest(List<TelemetryRecord> records) {
        sink.ingest(records, null, null, null);
    }

    private JsonNode json(String path, String token) throws Exception {
        return body(perform(get(path), token));
    }

    private static JsonNode byId(JsonNode list, long id) {
        for (JsonNode item : list) {
            if (item.get("id").asLong() == id) {
                return item;
            }
        }
        throw new AssertionError("no item " + id + " in " + list);
    }

    @Test
    void theFleetShowsWhereEachVehicleIsWhatItIsDoingAndWhoIsDriving() throws Exception {
        TenantFixture tenant = newTenant("Fleet view");
        String token = tenant.adminToken();
        Fleet fleet = fleet(tenant, "FMC150");
        long bare = body(perform(post("/api/v1/vehicles"), token, Map.of("regNo", "FB" + unique()))).get("id").asLong();
        long silent = fleet(tenant, "FMC920").vehicleId();

        // A run with driver tags, cut off while a driver's tag is still presented.
        List<TelemetryRecord> run = scenario(Scenario.DRIVER_TAGS, fleet.imei(), Instant.now().minus(6, ChronoUnit.HOURS), 21);
        int tagged = run.size() - 1;
        while (run.get(tagged).readings().get("driver_tag") == null) {
            tagged--;
        }
        run = run.subList(0, tagged + 1);
        Instant last = run.getLast().deviceTime();
        assertThat(last).isBefore(Instant.now());
        ingest(run);
        processor.process(fleet.deviceId(), true);

        JsonNode vehicles = json("/api/v1/fleet/vehicles", token);
        assertThat(vehicles).hasSize(3);
        JsonNode live = byId(vehicles, fleet.vehicleId());
        assertThat(live.get("status").asText()).isIn("MOVING", "IDLING", "PARKED");
        assertThat(live.get("regNo").asText()).isEqualTo(fleet.regNo());
        assertThat(live.get("deviceModel").asText()).isEqualTo("FMC150");
        assertThat(live.get("lat").asDouble()).isBetween(-20.0, -17.0);
        assertThat(live.get("lon").asDouble()).isBetween(30.0, 33.0);
        assertThat(OffsetDateTime.parse(live.get("deviceTime").asText()).toInstant()).isEqualTo(last);
        assertThat(byId(vehicles, bare).get("status").asText()).isEqualTo("NO_TRACKER");
        assertThat(byId(vehicles, bare).get("lat").isNull()).isTrue();
        assertThat(byId(vehicles, silent).get("status").asText()).isEqualTo("NO_DATA");
        assertThat(json("/api/v1/fleet/vehicles/" + fleet.vehicleId(), token)).isEqualTo(live);
        assertThat(status(perform(get("/api/v1/fleet/vehicles/0"), token))).isEqualTo(404);

        // The tag seen last is unknown until it is given to a driver; then the vehicle shows the driver's name.
        String tag = live.get("driverTag").asText();
        assertThat(tag).hasSize(16);
        assertThat(live.get("driverName").isNull()).isTrue();
        long driver = body(perform(post("/api/v1/drivers"), token, Map.of("name", "Tendai Moyo"))).get("id").asLong();
        long tagId = 0;
        for (JsonNode row : json("/api/v1/tags", token)) {
            if (row.get("tagId").asText().equals(tag)) {
                tagId = row.get("id").asLong();
            }
        }
        body(perform(put("/api/v1/tags/" + tagId + "/driver"), token, Map.of("driverId", driver)));
        live = json("/api/v1/fleet/vehicles/" + fleet.vehicleId(), token);
        assertThat(live.get("driverId").asLong()).isEqualTo(driver);
        assertThat(live.get("driverName").asText()).isEqualTo("Tendai Moyo");

        JsonNode summary = json("/api/v1/fleet/summary", token);
        assertThat(summary.get("vehicles").asInt()).isEqualTo(3);
        assertThat(summary.get("withTracker").asInt()).isEqualTo(2);
        assertThat(summary.get("noData").asInt()).isEqualTo(1);
        assertThat(summary.get("offline").asInt()).isZero();
        assertThat(summary.get("moving").asInt() + summary.get("idling").asInt() + summary.get("parked").asInt()).isEqualTo(1);

        // Silence past the tracker's limit: the vehicle reads OFFLINE whatever its last record said.
        body(perform(put("/api/v1/platform/devices/" + fleet.deviceId() + "/settings"), platformToken(),
                Map.of("ignitionSource", "AUTO", "offlineAfterS", 120)));
        systemDb.jdbc().sql("UPDATE device SET last_received_at = now() - interval '5 minutes' WHERE id = ?")
                .param(1, fleet.deviceId()).update();
        offline.run();
        live = json("/api/v1/fleet/vehicles/" + fleet.vehicleId(), token);
        assertThat(live.get("status").asText()).isEqualTo("OFFLINE");
        assertThat(live.get("statusSince").isNull()).isFalse();
        assertThat(live.get("lat").isNull()).isFalse();
        assertThat(json("/api/v1/fleet/summary", token).get("offline").asInt()).isEqualTo(1);
    }

    @Test
    void positionHistoryIsThinnedForLongPeriodsAndCapped() throws Exception {
        Fleet fleet = fleet(newTenant("History"), "FMC150");
        String token = fleet.tenant().adminToken();
        ingest(scenario(Scenario.OVERSPEED, fleet.imei(), yesterday(8), 12));
        processor.process(fleet.deviceId(), true);
        String range = "?from=" + yesterday(0) + "&to=" + Instant.now();

        JsonNode all = json("/api/v1/vehicles/" + fleet.vehicleId() + "/positions" + range, token);
        long total = all.get("total").asLong();
        assertThat(total).isGreaterThan(100);
        assertThat(all.get("bucketSeconds").asInt()).isZero();
        assertThat(all.get("points")).hasSize((int) total);
        Instant previous = Instant.EPOCH;
        for (JsonNode point : all.get("points")) {
            Instant time = OffsetDateTime.parse(point.get("time").asText()).toInstant();
            assertThat(time).isAfterOrEqualTo(previous);
            previous = time;
            assertThat(point.get("lat").asDouble()).isBetween(-20.0, -17.0);
        }

        // Asked for at most 40 points over the run itself: one fix per period, sized from the length of the run.
        String run = "?from=" + all.get("points").get(0).get("time").asText() + "&to=" + previous;
        JsonNode thinned = json("/api/v1/vehicles/" + fleet.vehicleId() + "/positions" + run + "&maxPoints=40", token);
        assertThat(thinned.get("total").asLong()).isEqualTo(total);
        assertThat(thinned.get("bucketSeconds").asInt()).isPositive();
        assertThat(thinned.get("points").size()).isBetween(20, 41);
        assertThat(thinned.get("points").get(0)).isEqualTo(all.get("points").get(0));

        // The default period is the last 24 hours; a period the wrong way round or too long is refused.
        assertThat(status(perform(get("/api/v1/vehicles/" + fleet.vehicleId() + "/positions"), token))).isEqualTo(200);
        assertThat(status(perform(get("/api/v1/vehicles/" + fleet.vehicleId() + "/positions?from=" + Instant.now()
                + "&to=" + yesterday(0)), token))).isEqualTo(400);
        assertThat(status(perform(get("/api/v1/vehicles/" + fleet.vehicleId() + "/positions?from="
                + Instant.now().minus(40, ChronoUnit.DAYS) + "&to=" + Instant.now()), token))).isEqualTo(400);
        assertThat(status(perform(get("/api/v1/vehicles/0/positions"), token))).isEqualTo(404);
    }

    @Test
    void tripsAcrossTheClientComeWithTheirPathAndWhatHappenedOnThem() throws Exception {
        TenantFixture tenant = newTenant("Trips");
        String token = tenant.adminToken();
        Fleet first = fleet(tenant, "FMC150");
        Fleet second = fleet(tenant, "FMC150");
        ingest(scenario(Scenario.OVERSPEED, first.imei(), yesterday(8), 12));
        ingest(scenario(Scenario.IGNITION_CYCLES, second.imei(), yesterday(5), 11));
        processor.process(first.deviceId(), true);
        processor.process(second.deviceId(), true);

        JsonNode trips = json("/api/v1/trips", token);
        assertThat(trips.size()).isGreaterThanOrEqualTo(3);
        assertThat(trips.findValuesAsText("regNo")).contains(first.regNo(), second.regNo());
        JsonNode ofFirst = json("/api/v1/trips?vehicleId=" + first.vehicleId(), token);
        assertThat(ofFirst).isNotEmpty();
        assertThat(ofFirst.findValuesAsText("regNo")).containsOnly(first.regNo());
        assertThat(ofFirst.size() + json("/api/v1/trips?vehicleId=" + second.vehicleId(), token).size()).isEqualTo(trips.size());
        assertThat(json("/api/v1/trips?driverId=0", token)).isEmpty();
        assertThat(status(perform(get("/api/v1/trips?from=" + Instant.now() + "&to=" + yesterday(0)), token))).isEqualTo(400);

        // The trip with the overspeed: its path lies inside the trip, and the event is listed with it.
        JsonNode events = json("/api/v1/events?type=OVERSPEED&vehicleId=" + first.vehicleId(), token);
        assertThat(events).isNotEmpty();
        Instant overspeedAt = OffsetDateTime.parse(events.get(0).get("startTime").asText()).toInstant();
        JsonNode detail = null;
        for (JsonNode trip : ofFirst) {
            Instant start = OffsetDateTime.parse(trip.get("startTime").asText()).toInstant();
            Instant end = OffsetDateTime.parse(trip.get("endTime").asText()).toInstant();
            if (!overspeedAt.isBefore(start) && !overspeedAt.isAfter(end)) {
                detail = json("/api/v1/trips/" + trip.get("id").asLong(), token);
            }
        }
        assertThat(detail).as("the trip during which the overspeed happened").isNotNull();
        JsonNode trip = detail.get("trip");
        assertThat(trip.get("status").asText()).isEqualTo("CLOSED");
        assertThat(trip.get("trackerOffline").asBoolean()).isFalse();
        assertThat(detail.get("events").findValuesAsText("type")).contains("OVERSPEED");
        JsonNode points = detail.get("path").get("points");
        assertThat(points.size()).isGreaterThan(10);
        Instant start = OffsetDateTime.parse(trip.get("startTime").asText()).toInstant();
        Instant end = OffsetDateTime.parse(trip.get("endTime").asText()).toInstant();
        for (JsonNode point : points) {
            assertThat(OffsetDateTime.parse(point.get("time").asText()).toInstant()).isBetween(start, end);
        }
        assertThat(json("/api/v1/trips/" + trip.get("id").asLong() + "?maxPoints=10", token).get("path").get("points").size())
                .isLessThanOrEqualTo(11);
        assertThat(status(perform(get("/api/v1/trips/0"), token))).isEqualTo(404);
    }

    @Test
    void aTripLeftOpenByASilentTrackerIsMarkedSo() throws Exception {
        Fleet fleet = fleet(newTenant("Silent"), "FMC920");
        String token = fleet.tenant().adminToken();
        Instant t = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        List<TelemetryRecord> records = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            records.add(record(fleet.imei(), t.plusSeconds(30L * i), true, true, 70, -17.8 - i * 0.005));
        }
        ingest(records);
        processor.process(fleet.deviceId(), true);
        JsonNode open = json("/api/v1/trips?vehicleId=" + fleet.vehicleId(), token).get(0);
        assertThat(open.get("status").asText()).isEqualTo("OPEN");
        assertThat(open.get("trackerOffline").asBoolean()).isFalse();

        // Default limit: silent for more than 7,320 s.
        systemDb.jdbc().sql("UPDATE device SET last_received_at = now() - interval '170 minutes' WHERE id = ?")
                .param(1, fleet.deviceId()).update();
        offline.run();
        open = json("/api/v1/trips/" + open.get("id").asLong(), token).get("trip");
        assertThat(open.get("status").asText()).isEqualTo("OPEN");
        assertThat(open.get("trackerOffline").asBoolean()).isTrue();
        assertThat(OffsetDateTime.parse(open.get("endTime").asText()).toInstant()).isEqualTo(t.plusSeconds(30L * 39));
    }

    @Test
    void theLiveStreamCarriesOnlyTheClientsOwnVehicles() throws Exception {
        Fleet a = fleet(newTenant("Stream A"), "FMC920");
        Fleet b = fleet(newTenant("Stream B"), "FMC920");
        Instant t = Instant.now().minus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        ingest(List.of(record(a.imei(), t, true, true, 60, -17.80), record(b.imei(), t, true, true, 50, -18.90)));
        processor.process(a.deviceId(), true);
        processor.process(b.deviceId(), true);

        // The test context ends a stream after two seconds (ift.stream.max-duration) and looks every 200 ms.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            String tokenA = a.tenant().adminToken();
            String tokenB = b.tenant().adminToken();
            Future<String> streamA = pool.submit(() -> perform(get(LiveStreamController.PATH), tokenA).getResponse().getContentAsString());
            Future<String> streamB = pool.submit(() -> perform(get(LiveStreamController.PATH), tokenB).getResponse().getContentAsString());
            Thread.sleep(700);
            ingest(List.of(record(a.imei(), t.plusSeconds(60), true, true, 64, -17.85)));
            processor.process(a.deviceId(), true);

            List<String[]> eventsA = events(streamA.get(20, TimeUnit.SECONDS));
            List<String[]> eventsB = events(streamB.get(20, TimeUnit.SECONDS));

            // A: everything first, then the vehicle that moved, then the end of the stream.
            assertThat(eventsA.stream().map(e -> e[0])).containsExactly("snapshot", "vehicles", "expired");
            JsonNode snapshot = json.readTree(eventsA.get(0)[1]);
            assertThat(snapshot).hasSize(1);
            assertThat(snapshot.get(0).get("regNo").asText()).isEqualTo(a.regNo());
            assertThat(snapshot.get(0).get("lat").asDouble()).isEqualTo(-17.80);
            JsonNode update = json.readTree(eventsA.get(1)[1]);
            assertThat(update).hasSize(1);
            assertThat(update.get(0).get("id").asLong()).isEqualTo(a.vehicleId());
            assertThat(update.get(0).get("lat").asDouble()).isEqualTo(-17.85);
            assertThat(update.get(0).get("speedKmh").asDouble()).isEqualTo(64.0);

            // B: its own vehicle, nothing of A's, and no update because nothing of B's changed.
            assertThat(eventsB.stream().map(e -> e[0])).containsExactly("snapshot", "expired");
            assertThat(eventsB.get(0)[1]).contains(b.regNo()).doesNotContain(a.regNo()).doesNotContain("-17.8");
        } finally {
            pool.shutdownNow();
        }

        // Staff belong to no client: there is nothing to stream.
        assertThat(status(perform(get(LiveStreamController.PATH), platformToken()))).isEqualTo(403);
        assertThat(status(perform(get(LiveStreamController.PATH), null))).isEqualTo(401);
    }

    /** Server-Sent Events as [event, data] pairs; comments (keep-alives) are skipped. */
    private static List<String[]> events(String stream) {
        List<String[]> events = new ArrayList<>();
        for (String block : stream.split("\n\n")) {
            String event = null;
            String data = null;
            for (String line : block.split("\n")) {
                if (line.startsWith("event: ")) {
                    event = line.substring(7);
                } else if (line.startsWith("data: ")) {
                    data = line.substring(6);
                }
            }
            if (event != null) {
                events.add(new String[]{event, data});
            }
        }
        return events;
    }

    @Test
    void staffCanSetAClientUpAndSeeWhatATrackerSends() throws Exception {
        String platform = platformToken();
        TenantFixture tenant = newTenant("Set-up");
        String base = "/api/v1/platform/tenants/" + tenant.tenantId();

        // The client's users, without password hashes.
        JsonNode users = json(base + "/users", platform);
        assertThat(users).hasSize(1);
        assertThat(users.get(0).get("email").asText()).isEqualTo(tenant.adminEmail());
        assertThat(users.get(0).get("role").asText()).isEqualTo("TENANT_ADMIN");
        assertThat(users.get(0).has("passwordHash")).isFalse();

        // A vehicle created by staff belongs to the client and is what a tracker is then fitted to.
        String reg = "st" + unique();
        JsonNode vehicle = body(perform(post(base + "/vehicles"), platform, Map.of("regNo", reg, "make", "Scania", "speedLimitKmh", 80)));
        assertThat(vehicle.get("regNo").asText()).isEqualTo(reg.toUpperCase());
        assertThat(vehicle.get("deviceId").isNull()).isTrue();
        long vehicleId = vehicle.get("id").asLong();
        assertThat(json("/api/v1/vehicles/" + vehicleId, tenant.adminToken()).get("speedLimitKmh").asInt()).isEqualTo(80);
        String imei = newImei();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform,
                Map.of("tenantId", tenant.tenantId(), "vehicleId", vehicleId,
                        "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        assertThat(byId(json(base + "/vehicles", platform), vehicleId).get("deviceId").asLong()).isEqualTo(device);

        // Before anything arrives the diagnostics are empty, not an error.
        JsonNode quiet = json("/api/v1/platform/devices/" + device + "/diagnostics", platform);
        assertThat(quiet.get("imei").asText()).isEqualTo(imei);
        assertThat(quiet.get("regNo").asText()).isEqualTo(reg.toUpperCase());
        assertThat(quiet.get("lastSeen").isNull()).isTrue();
        assertThat(quiet.get("positions24h").asLong()).isZero();
        assertThat(quiet.get("readingsSeen")).isEmpty();

        List<TelemetryRecord> run = scenario(Scenario.OVERSPEED, imei, Instant.now().minus(4, ChronoUnit.HOURS), 5);
        ingest(run);
        processor.process(device, true);
        JsonNode diagnostics = json("/api/v1/platform/devices/" + device + "/diagnostics", platform);
        assertThat(diagnostics.get("tenantName").asText()).startsWith("Set-up");
        assertThat(OffsetDateTime.parse(diagnostics.get("lastSeen").asText()).toInstant()).isEqualTo(run.getLast().deviceTime());
        assertThat(diagnostics.get("positions24h").asLong()).isEqualTo(run.size());
        assertThat(diagnostics.get("fixValid").isBoolean()).isTrue();
        assertThat(diagnostics.get("lat").asDouble()).isBetween(-20.0, -17.0);
        assertThat(diagnostics.get("supplyVoltageMv").asInt()).isGreaterThan(9_000);
        assertThat(diagnostics.get("readings").isObject()).isTrue();
        assertThat(diagnostics.get("readingsSeen").findValuesAsText("key")).contains("ignition", "ext_voltage_mv", "can_rpm");

        // No such client or tracker; the stock tenant takes no vehicles; one registration once per client.
        assertThat(status(perform(get("/api/v1/platform/tenants/0/users"), platform))).isEqualTo(404);
        assertThat(status(perform(get("/api/v1/platform/tenants/0/vehicles"), platform))).isEqualTo(404);
        assertThat(status(perform(get("/api/v1/platform/devices/0/diagnostics"), platform))).isEqualTo(404);
        long stock = systemDb.jdbc().sql("SELECT id FROM tenant WHERE internal").query(Long.class).single();
        assertThat(status(perform(post("/api/v1/platform/tenants/" + stock + "/vehicles"), platform, Map.of("regNo", "X1")))).isEqualTo(400);
        assertThat(status(perform(post(base + "/vehicles"), platform, Map.of("regNo", "")))).isEqualTo(400);
    }
}
