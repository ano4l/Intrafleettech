package com.intrafleettech.processing;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.ingest.AvlRecordAdapter;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.ingest.TelemetrySink;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The processing engine against the real database (progress.md Phase 3): positions go in through the sink, the
 * processor is run by hand, and the trips, events and live rows are read back, through the client API where there
 * is one.
 */
class ProcessingTest extends IntegrationTest {

    private static final Route ROUTE = Route.classpath("harare-mutare");

    @Autowired
    private TelemetrySink sink;
    @Autowired
    private DeviceProcessor processor;
    @Autowired
    private OfflineCheck offline;

    private record Fleet(TenantFixture tenant, long vehicleId, long deviceId, String imei) {
    }

    private long newVehicle(TenantFixture tenant, Map<String, Object> extra) throws Exception {
        Map<String, Object> request = new java.util.HashMap<>(extra);
        request.put("regNo", "PR" + unique());
        return body(perform(post("/api/v1/vehicles"), tenant.adminToken(), request)).get("id").asLong();
    }

    /** A tracker of the given model on a new vehicle of the client, since 30 days ago. */
    private Fleet fleet(TenantFixture tenant, String model, Map<String, Object> vehicle) throws Exception {
        long vehicleId = newVehicle(tenant, vehicle);
        String imei = newImei();
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", model))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform, Map.of(
                "tenantId", tenant.tenantId(), "vehicleId", vehicleId,
                "effectiveFrom", Instant.now().minus(30, ChronoUnit.DAYS).toString())));
        return new Fleet(tenant, vehicleId, device, imei);
    }

    private Fleet fleet(String model) throws Exception {
        return fleet(newTenant("Processing"), model, Map.of());
    }

    private static List<TelemetryRecord> scenario(Scenario scenario, TrackerModel model, String imei, Instant start, long seed) {
        List<TelemetryRecord> records = new ArrayList<>();
        for (AvlRecord record : ScenarioGenerator.generate(scenario, model, ROUTE, start, 30, seed)) {
            records.add(AvlRecordAdapter.toRecord(imei, record, Instant.now(), TelemetryRecord.Source.OWN_GATEWAY, null));
        }
        return records;
    }

    /** Yesterday at the given hour, UTC. */
    private static Instant yesterday(int hour) {
        return Instant.now().truncatedTo(ChronoUnit.DAYS).minus(1, ChronoUnit.DAYS).plus(hour, ChronoUnit.HOURS);
    }

    /** A working day: three short trips in the morning, a long run with an overspeed, a run with a driver change. */
    private static List<TelemetryRecord> day(String imei) {
        List<TelemetryRecord> records = new ArrayList<>();
        records.addAll(scenario(Scenario.IGNITION_CYCLES, TrackerModel.FMC150, imei, yesterday(5), 11));
        records.addAll(scenario(Scenario.OVERSPEED, TrackerModel.FMC150, imei, yesterday(8), 12));
        records.addAll(scenario(Scenario.DRIVER_TAGS, TrackerModel.FMC150, imei, yesterday(14), 13));
        return records;
    }

    private static TelemetryRecord record(String imei, Instant time, boolean ignition, boolean moving, double kmh, Double lat) {
        return new TelemetryRecord(imei, time, Instant.now(), lat, lat == null ? null : 31.05, 1400, kmh, 0, lat == null ? 0 : 9,
                lat != null, 0, 0, Map.of("ignition", ignition, "movement", moving), TelemetryRecord.Source.OWN_GATEWAY, null);
    }

    private void ingest(List<TelemetryRecord> records) {
        sink.ingest(records, null, null, null);
    }

    private DeviceProcessor.Result process(long deviceId) {
        return processor.process(deviceId, true);
    }

    /** The tracker's trips as JSON, without the columns named. */
    private String trips(long deviceId, String... without) {
        return table("trip", "start_time", deviceId, without);
    }

    private String events(long deviceId, String... without) {
        return table("event", "start_time, type", deviceId, without);
    }

    private String table(String table, String order, long deviceId, String... without) {
        StringBuilder row = new StringBuilder("to_jsonb(t) - 'generation' - 'updated_at'");
        for (String column : without) {
            row.append(" - '").append(column).append("'");
        }
        return systemDb.jdbc().sql("SELECT COALESCE(jsonb_agg(" + row + " ORDER BY " + order + "), '[]'::jsonb)::text FROM "
                + table + " t WHERE device_id = ?").param(1, deviceId).query(String.class).single();
    }

    private long count(String sql, Object... params) {
        var statement = systemDb.jdbc().sql(sql);
        for (int i = 0; i < params.length; i++) {
            statement = statement.param(i + 1, params[i]);
        }
        return statement.query(Long.class).single();
    }

    private Map<String, Object> live(long deviceId) {
        return systemDb.jdbc().sql("SELECT status, offline_since, driver_tag FROM device_latest WHERE device_id = ?")
                .param(1, deviceId).query().singleRow();
    }

    private JsonNode tripsOf(Fleet fleet) throws Exception {
        return body(perform(get("/api/v1/vehicles/" + fleet.vehicleId() + "/trips"), fleet.tenant().adminToken()));
    }

    private JsonNode eventsOf(Fleet fleet, String query) throws Exception {
        return body(perform(get("/api/v1/events?vehicleId=" + fleet.vehicleId() + query), fleet.tenant().adminToken()));
    }

    // ----------------------------------------------------------------------------------- P3-1: the framework

    /** P3-1 "done when": a shuffled copy of a day's positions gives the same trips and events as the ordered one. */
    @Test
    void shuffledPositionsGiveTheSameTripsAndEventsAsOrderedOnes() throws Exception {
        TenantFixture tenant = newTenant("Shuffle");
        Fleet ordered = fleet(tenant, "FMC150", Map.of());
        Fleet shuffled = fleet(tenant, "FMC150", Map.of());

        ingest(day(ordered.imei()));
        DeviceProcessor.Result first = process(ordered.deviceId());
        assertThat(first.rewound()).isFalse();
        assertThat(first.positions()).isGreaterThan(700);

        // The same day in random order, in eight deliveries, processed after each.
        List<TelemetryRecord> records = day(shuffled.imei());
        Collections.shuffle(records, new Random(7));
        int rewinds = 0;
        for (int from = 0; from < records.size(); from += records.size() / 8 + 1) {
            ingest(records.subList(from, Math.min(records.size(), from + records.size() / 8 + 1)));
            rewinds += process(shuffled.deviceId()).rewound() ? 1 : 0;
        }
        assertThat(rewinds).as("every delivery after the first reaches back").isEqualTo(7);

        String[] perTracker = {"id", "device_id", "vehicle_id"};
        assertThat(trips(shuffled.deviceId(), perTracker)).isEqualTo(trips(ordered.deviceId(), perTracker));
        assertThat(events(shuffled.deviceId(), perTracker)).isEqualTo(events(ordered.deviceId(), perTracker));

        // And the day is what it should be: three short trips, the long run, the run with the driver change.
        JsonNode trips = tripsOf(ordered);
        assertThat(trips).hasSize(5);
        assertThat(trips).allSatisfy(trip -> assertThat(trip.get("status").asText()).isEqualTo("CLOSED"));
        assertThat(eventsOf(ordered, "&type=OVERSPEED")).hasSize(1);
        assertThat(count("SELECT rewinds FROM device_state WHERE device_id = ?", shuffled.deviceId())).isEqualTo(7);
        assertThat(count("SELECT count(*) FROM device_checkpoint WHERE device_id = ?", ordered.deviceId()))
                .as("a saved state for about every hour in which the tracker reported").isBetween(5L, 14L);
    }

    /** Positions that arrive late (a coverage gap, uploaded afterwards) are folded in where they belong. */
    @Test
    void aBacklogThatArrivesLateRewritesWhatCameAfterIt() throws Exception {
        TenantFixture tenant = newTenant("Backlog");
        Fleet reference = fleet(tenant, "FMC150", Map.of());
        Fleet late = fleet(tenant, "FMC150", Map.of());
        ingest(day(reference.imei()));
        process(reference.deviceId());

        // The morning arrives live, the long run does not, the afternoon does.
        List<TelemetryRecord> records = day(late.imei());
        List<TelemetryRecord> morning = records.stream().filter(r -> r.deviceTime().isBefore(yesterday(8))).toList();
        List<TelemetryRecord> longRun = records.stream()
                .filter(r -> !r.deviceTime().isBefore(yesterday(8)) && r.deviceTime().isBefore(yesterday(14))).toList();
        List<TelemetryRecord> afternoon = records.stream().filter(r -> !r.deviceTime().isBefore(yesterday(14))).toList();
        ingest(morning);
        process(late.deviceId());
        ingest(afternoon);
        assertThat(process(late.deviceId()).rewound()).isFalse();
        JsonNode before = tripsOf(late);
        assertThat(before).hasSize(4);
        // Someone deals with an event of the afternoon before the backlog arrives.
        JsonNode unknownTag = eventsOf(late, "&type=UNKNOWN_TAG").get(0);
        body(perform(post("/api/v1/events/" + unknownTag.get("id").asLong() + "/acknowledge"), late.tenant().adminToken()));

        // The backlog. While it is still arriving the rewind waits; once asked to go ahead it runs.
        ingest(longRun);
        assertThat(processor.process(late.deviceId()).outcome()).isEqualTo(DeviceProcessor.Outcome.DEFERRED);
        // A tracker that never goes quiet is not put off for ever: once its oldest waiting record has waited
        // long enough (two minutes), the rewind runs although records are still arriving.
        systemDb.jdbc().sql("""
                        UPDATE position SET inserted_at = now() - interval '3 minutes'
                        WHERE device_id = :d AND (device_time, event_io_id) = (
                            SELECT device_time, event_io_id FROM position
                            WHERE device_id = :d AND ingest_seq > (SELECT last_processed_seq FROM device_state WHERE device_id = :d)
                            ORDER BY ingest_seq LIMIT 1)""")
                .param("d", late.deviceId()).update();
        DeviceProcessor.Result result = processor.process(late.deviceId());
        assertThat(result.outcome()).isEqualTo(DeviceProcessor.Outcome.DONE);
        assertThat(result.rewound()).isTrue();
        assertThat(result.positions()).as("the backlog and everything after it").isGreaterThan(longRun.size());

        String[] perTracker = {"id", "device_id", "vehicle_id", "acknowledged_by", "acknowledged_at"};
        assertThat(trips(late.deviceId(), perTracker)).isEqualTo(trips(reference.deviceId(), perTracker));
        assertThat(events(late.deviceId(), perTracker)).isEqualTo(events(reference.deviceId(), perTracker));

        // The trips that were there keep their ids; the acknowledgement is still there.
        JsonNode after = tripsOf(late);
        assertThat(after).hasSize(5);
        for (JsonNode trip : before) {
            assertThat(after).anySatisfy(kept -> {
                assertThat(kept.get("id").asLong()).isEqualTo(trip.get("id").asLong());
                assertThat(kept.get("startTime").asText()).isEqualTo(trip.get("startTime").asText());
            });
        }
        JsonNode stillAcknowledged = body(perform(get("/api/v1/events/" + unknownTag.get("id").asLong()), late.tenant().adminToken()));
        assertThat(stillAcknowledged.get("acknowledgedAt").isNull()).isFalse();
    }

    /** P3-8: process, force a full rewind, and nothing derived has changed, not even an id. */
    @Test
    void derivingEverythingAgainChangesNothing() throws Exception {
        Fleet fleet = fleet("FMC150");
        ingest(day(fleet.imei()));
        process(fleet.deviceId());
        String trips = trips(fleet.deviceId());
        String events = events(fleet.deviceId());
        assertThat(trips).contains("\"status\": \"CLOSED\"");

        assertThat(status(perform(post("/api/v1/platform/devices/" + fleet.deviceId() + "/reprocess"), platformToken()))).isEqualTo(202);
        DeviceProcessor.Result result = processor.process(fleet.deviceId());
        assertThat(result.rewound()).isTrue();
        assertThat(result.positions()).isEqualTo((int) count("SELECT count(*) FROM position WHERE device_id = ?", fleet.deviceId()));
        assertThat(trips(fleet.deviceId())).isEqualTo(trips);
        assertThat(events(fleet.deviceId())).isEqualTo(events);
        assertThat(count("SELECT count(*) FROM processing_request WHERE device_id = ?", fleet.deviceId())).isZero();

        // From the middle of the day, too.
        body(perform(post("/api/v1/platform/devices/" + fleet.deviceId() + "/reprocess"), platformToken(),
                Map.of("from", yesterday(10).toString())));
        DeviceProcessor.Result partial = processor.process(fleet.deviceId());
        assertThat(partial.rewound()).isTrue();
        assertThat(partial.positions()).as("from the saved state before 10:00, not from the beginning")
                .isLessThan(result.positions() * 3 / 4).isGreaterThan(result.positions() / 3);
        assertThat(trips(fleet.deviceId())).isEqualTo(trips);
        assertThat(events(fleet.deviceId())).isEqualTo(events);

        // Nothing new: nothing to do.
        assertThat(processor.process(fleet.deviceId()).outcome()).isEqualTo(DeviceProcessor.Outcome.IDLE);

        // A state written by another version of the engine is not trusted: everything is derived again.
        systemDb.jdbc().sql("UPDATE device_state SET state_version = state_version - 1 WHERE device_id = ?")
                .param(1, fleet.deviceId()).update();
        DeviceProcessor.Result upgraded = processor.process(fleet.deviceId());
        assertThat(upgraded.rewound()).isTrue();
        assertThat(upgraded.positions()).isEqualTo(result.positions());
        assertThat(trips(fleet.deviceId())).isEqualTo(trips);
        assertThat(events(fleet.deviceId())).isEqualTo(events);
        assertThat(count("SELECT state_version FROM device_state WHERE device_id = ?", fleet.deviceId()))
                .isEqualTo(EngineState.VERSION);
    }

    /** Positions one at a time, processed after each, end where one big delivery ends. */
    @Test
    void recordByRecordEndsWhereOneDeliveryEnds() throws Exception {
        TenantFixture tenant = newTenant("Steps");
        Fleet whole = fleet(tenant, "FMC150", Map.of());
        Fleet steps = fleet(tenant, "FMC150", Map.of());
        ingest(scenario(Scenario.OVERSPEED, TrackerModel.FMC150, whole.imei(), yesterday(8), 5));
        process(whole.deviceId());
        for (TelemetryRecord record : scenario(Scenario.OVERSPEED, TrackerModel.FMC150, steps.imei(), yesterday(8), 5)) {
            ingest(List.of(record));
            assertThat(process(steps.deviceId()).rewound()).isFalse();
        }
        String[] perTracker = {"id", "device_id", "vehicle_id"};
        assertThat(trips(steps.deviceId(), perTracker)).isEqualTo(trips(whole.deviceId(), perTracker));
        assertThat(events(steps.deviceId(), perTracker)).isEqualTo(events(whole.deviceId(), perTracker));
    }

    // ------------------------------------------------------------------------------------------ P3-2: status

    @Test
    void statusFollowsTheNewestRecordAndSilenceMeansOffline() throws Exception {
        Fleet fleet = fleet("FMC920");
        Instant t = Instant.now().minus(40, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        ingest(List.of(record(fleet.imei(), t, true, true, 60, -17.80)));
        process(fleet.deviceId());
        assertThat(live(fleet.deviceId())).containsEntry("status", "MOVING");
        ingest(List.of(record(fleet.imei(), t.plusSeconds(60), true, false, 0, -17.81)));
        process(fleet.deviceId());
        assertThat(live(fleet.deviceId())).containsEntry("status", "IDLING");
        ingest(List.of(record(fleet.imei(), t.plusSeconds(120), false, false, 0, -17.81)));
        process(fleet.deviceId());
        assertThat(live(fleet.deviceId())).containsEntry("status", "PARKED");
        // Reporting, but without a fix for ten minutes.
        ingest(List.of(record(fleet.imei(), t.plusSeconds(180), false, false, 0, null),
                record(fleet.imei(), t.plusSeconds(800), false, false, 0, null)));
        process(fleet.deviceId());
        assertThat(live(fleet.deviceId())).containsEntry("status", "NO_GPS");

        // Nothing is overdue yet.
        offline.run();
        assertThat(live(fleet.deviceId()).get("offline_since")).isNull();

        // Staff set this tracker's limit to two minutes; then nothing arrives for five.
        body(perform(put("/api/v1/platform/devices/" + fleet.deviceId() + "/settings"), platformToken(),
                Map.of("ignitionSource", "AUTO", "offlineAfterS", 120)));
        systemDb.jdbc().sql("UPDATE device SET last_received_at = now() - interval '5 minutes' WHERE id = ?")
                .param(1, fleet.deviceId()).update();
        offline.run();
        assertThat(live(fleet.deviceId()).get("offline_since")).isNotNull();
        JsonNode events = eventsOf(fleet, "&type=OFFLINE");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("endTime").isNull()).isTrue();
        offline.run();
        assertThat(eventsOf(fleet, "&type=OFFLINE")).as("raised once").hasSize(1);

        // A full rewind neither removes nor repeats what the clock raised.
        processor.request(fleet.deviceId(), null, "test");
        process(fleet.deviceId());
        assertThat(eventsOf(fleet, "&type=OFFLINE")).hasSize(1);
        assertThat(live(fleet.deviceId()).get("offline_since")).as("a rewind is not data arriving").isNotNull();

        // The tracker is back.
        ingest(List.of(record(fleet.imei(), t.plusSeconds(900), true, false, 0, -17.81)));
        process(fleet.deviceId());
        assertThat(live(fleet.deviceId())).containsEntry("status", "IDLING");
        assertThat(live(fleet.deviceId()).get("offline_since")).isNull();
        assertThat(eventsOf(fleet, "&type=OFFLINE").get(0).get("endTime").isNull()).isFalse();
    }

    // --------------------------------------------------------------------------------------- P3-4: overspeed

    @Test
    void anOverspeedSeenByServerAndTrackerIsOneEvent() throws Exception {
        Fleet fleet = fleet("FMC150");
        List<TelemetryRecord> records = scenario(Scenario.OVERSPEED, TrackerModel.FMC150, fleet.imei(), yesterday(8), 21);
        ingest(records);
        process(fleet.deviceId());

        List<TelemetryRecord> over = records.stream().filter(r -> r.speedKmh() > 100).toList();
        TelemetryRecord firstBelow = records.get(records.indexOf(over.getLast()) + 1);
        JsonNode events = eventsOf(fleet, "&type=OVERSPEED");
        assertThat(events).hasSize(1);
        JsonNode event = events.get(0);
        assertThat(Instant.parse(event.get("startTime").asText())).isEqualTo(over.getFirst().deviceTime());
        assertThat(Instant.parse(event.get("endTime").asText())).isEqualTo(firstBelow.deviceTime());
        assertThat(event.get("payload").get("maxSpeedKmh").asDouble())
                .isEqualTo(over.stream().mapToDouble(TelemetryRecord::speedKmh).max().orElseThrow());
        assertThat(event.get("payload").get("limitKmh").asInt()).isEqualTo(100);
        assertThat(event.get("payload").get("deviceReported").get("startTime").asText())
                .isEqualTo(over.getFirst().deviceTime().toString());
        assertThat(event.get("lat").asDouble()).isEqualTo(over.getFirst().lat());

        // The tracker's own report is there, folded into the event above.
        assertThat(eventsOf(fleet, "&type=DEVICE_OVERSPEED")).isEmpty();
        JsonNode merged = eventsOf(fleet, "&type=DEVICE_OVERSPEED&includeMerged=true");
        assertThat(merged).hasSize(1);
        assertThat(Instant.parse(merged.get(0).get("mergedInto").asText())).isEqualTo(over.getFirst().deviceTime());

        // A replay does not make a second one.
        processor.request(fleet.deviceId(), null, "test");
        process(fleet.deviceId());
        assertThat(eventsOf(fleet, "&type=OVERSPEED")).hasSize(1);
        assertThat(eventsOf(fleet, "&type=OVERSPEED").get(0).get("id").asLong()).isEqualTo(event.get("id").asLong());
    }

    @Test
    void theSpeedLimitComesFromTheVehicleThenTheClient() throws Exception {
        TenantFixture tenant = newTenant("Limits");
        Fleet own = fleet(tenant, "FMC920", Map.of("speedLimitKmh", 70));
        Fleet clientDefault = fleet(tenant, "FMC920", Map.of());
        body(perform(put("/api/v1/platform/tenants/" + tenant.tenantId() + "/settings"), platformToken(),
                Map.of("defaultSpeedLimitKmh", 75)));
        // NORMAL cruises at 76 to 84 km/h: over both limits, under the 100 of last resort.
        ingest(scenario(Scenario.NORMAL, TrackerModel.FMC920, own.imei(), yesterday(8), 3));
        ingest(scenario(Scenario.NORMAL, TrackerModel.FMC920, clientDefault.imei(), yesterday(8), 3));
        process(own.deviceId());
        process(clientDefault.deviceId());

        assertThat(eventsOf(own, "&type=OVERSPEED")).isNotEmpty()
                .allSatisfy(event -> assertThat(event.get("payload").get("limitKmh").asInt()).isEqualTo(70));
        assertThat(eventsOf(clientDefault, "&type=OVERSPEED")).isNotEmpty()
                .allSatisfy(event -> assertThat(event.get("payload").get("limitKmh").asInt()).isEqualTo(75));
    }

    // ------------------------------------------------------------------------------------- P3-5: driver tags

    @Test
    void anUnknownTagIsCreatedAndItsTripsFollowWhenItGetsADriver() throws Exception {
        Fleet fleet = fleet("FMC150");
        String token = fleet.tenant().adminToken();
        ingest(scenario(Scenario.DRIVER_TAGS, TrackerModel.FMC150, fleet.imei(), yesterday(8), 31));
        process(fleet.deviceId());
        String tagA = String.format("%016X", ScenarioGenerator.DRIVER_TAG_A);
        String tagB = String.format("%016X", ScenarioGenerator.DRIVER_TAG_B);

        // Both tags were unknown: they now exist without a driver, and each raised an event.
        JsonNode unassigned = body(perform(get("/api/v1/tags?unassigned=true"), token));
        assertThat(unassigned).extracting(tag -> tag.get("tagId").asText()).containsExactlyInAnyOrder(tagA, tagB);
        assertThat(unassigned).allSatisfy(tag -> assertThat(tag.get("firstSeen").isNull()).isFalse());
        assertThat(eventsOf(fleet, "&type=UNKNOWN_TAG")).hasSize(2);

        // The driver changed half-way: the trip is the second driver's.
        JsonNode trip = tripsOf(fleet).get(0);
        assertThat(tripsOf(fleet)).hasSize(1);
        assertThat(trip.get("driverTag").asText()).isEqualTo(tagB);
        assertThat(trip.get("driverId").isNull()).isTrue();

        // The tag gets its driver: the trip, recorded before, is now hers.
        long tendai = body(perform(post("/api/v1/drivers"), token, Map.of("name", "Tendai"))).get("id").asLong();
        long tagBId = 0;
        for (JsonNode tag : unassigned) {
            if (tag.get("tagId").asText().equals(tagB)) {
                tagBId = tag.get("id").asLong();
            }
        }
        body(perform(put("/api/v1/tags/" + tagBId + "/driver"), token, Map.of("driverId", tendai)));
        trip = tripsOf(fleet).get(0);
        assertThat(trip.get("driverId").asLong()).isEqualTo(tendai);
        assertThat(trip.get("driverName").asText()).isEqualTo("Tendai");

        // The tag is handed on to someone else: what was driven before stays Tendai's, also after a replay.
        long farai = body(perform(post("/api/v1/drivers"), token, Map.of("name", "Farai"))).get("id").asLong();
        body(perform(put("/api/v1/tags/" + tagBId + "/driver"), token, Map.of("driverId", farai)));
        processor.request(fleet.deviceId(), null, "test");
        process(fleet.deviceId());
        assertThat(tripsOf(fleet).get(0).get("driverId").asLong()).isEqualTo(tendai);
        assertThat(eventsOf(fleet, "&type=UNKNOWN_TAG")).as("the record of the day the tags were unknown stays").hasSize(2);

        // A new trip with that tag is Farai's, and raises no unknown-tag event.
        Instant today = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        List<TelemetryRecord> again = new ArrayList<>();
        for (int i = 0; i <= 20; i++) {
            again.add(new TelemetryRecord(fleet.imei(), today.plusSeconds(30L * i), Instant.now(), -17.8 - i * 0.005, 31.05,
                    1400, i == 20 ? 0 : 60, 180, 9, true, 0, 0,
                    Map.of("ignition", i < 20, "movement", i < 20, "driver_tag", tagB),
                    TelemetryRecord.Source.OWN_GATEWAY, null));
        }
        ingest(again);
        process(fleet.deviceId());
        JsonNode trips = tripsOf(fleet);
        assertThat(trips).hasSize(2);
        assertThat(trips.get(0).get("driverId").asLong()).as("newest first").isEqualTo(farai);
        assertThat(eventsOf(fleet, "&type=UNKNOWN_TAG")).hasSize(2);
    }

    @Test
    void aTripWithoutATagIsReportedOnlyWhereATagIsRequired() throws Exception {
        TenantFixture tenant = newTenant("Tags");
        Fleet required = fleet(tenant, "FMC150", Map.of("requiresDriverTag", true));
        Fleet relaxed = fleet(tenant, "FMC150", Map.of());
        ingest(scenario(Scenario.IGNITION_CYCLES, TrackerModel.FMC150, required.imei(), yesterday(8), 41));
        ingest(scenario(Scenario.IGNITION_CYCLES, TrackerModel.FMC150, relaxed.imei(), yesterday(8), 41));
        process(required.deviceId());
        process(relaxed.deviceId());

        assertThat(tripsOf(required)).hasSize(3);
        assertThat(eventsOf(required, "&type=NO_DRIVER_TAG")).hasSize(3);
        assertThat(tripsOf(relaxed)).hasSize(3);
        assertThat(eventsOf(relaxed, "&type=NO_DRIVER_TAG")).isEmpty();
    }

    // ------------------------------------------------------------------------------------- P3-6: engine data

    @Test
    void engineReadingsAreReportedWhereTheVehicleDeliversThem() throws Exception {
        TenantFixture tenant = newTenant("Engine");
        Fleet basic = fleet(tenant, "FMC920", Map.of());
        Fleet can = fleet(tenant, "FMC150", Map.of());
        Fleet bare = new Fleet(tenant, newVehicle(tenant, Map.of()), 0, null);
        ingest(scenario(Scenario.NORMAL, TrackerModel.FMC920, basic.imei(), yesterday(8), 51));
        ingest(scenario(Scenario.NORMAL, TrackerModel.FMC150, can.imei(), yesterday(8), 51));

        // FMC920: no engine readings, no errors; mileage falls back to the tracker's own odometer.
        JsonNode telemetry = body(perform(get("/api/v1/vehicles/" + basic.vehicleId() + "/telemetry"), tenant.adminToken()));
        assertThat(telemetry.get("model").asText()).isEqualTo("FMC920");
        assertThat(reading(telemetry, "engineSpeed").get("available").asBoolean()).isFalse();
        assertThat(reading(telemetry, "fuelLevelPercent").get("available").asBoolean()).isFalse();
        assertThat(reading(telemetry, "engineTime").get("available").asBoolean()).isFalse();
        assertThat(reading(telemetry, "mileage").get("source").asText()).isEqualTo("odometer_m");
        assertThat(reading(telemetry, "supplyVoltage").get("available").asBoolean()).isTrue();

        // FMC150: what the simulator sends, with the vehicle's own mileage preferred.
        telemetry = body(perform(get("/api/v1/vehicles/" + can.vehicleId() + "/telemetry"), tenant.adminToken()));
        assertThat(reading(telemetry, "mileage").get("source").asText()).isEqualTo("can_mileage_m");
        assertThat(reading(telemetry, "mileage").get("value").asLong()).isGreaterThan(150_000_000L);
        assertThat(reading(telemetry, "engineTime").get("source").asText()).isEqualTo("can_engine_minutes");
        assertThat(reading(telemetry, "engineSpeed").get("available").asBoolean()).isTrue();
        assertThat(reading(telemetry, "fuelLevelPercent").get("value").asInt()).isBetween(1, 100);
        assertThat(reading(telemetry, "fuelUsed").get("available").asBoolean()).isTrue();
        assertThat(reading(telemetry, "coolantTemperature").get("available").asBoolean()).isTrue();
        assertThat(reading(telemetry, "fuelLevel").get("available").asBoolean()).as("litres are not sent, only percent").isFalse();
        assertThat(reading(telemetry, "fuelLevel").get("seenAt").isNull()).isTrue();

        // A vehicle with no tracker: everything "not available".
        telemetry = body(perform(get("/api/v1/vehicles/" + bare.vehicleId() + "/telemetry"), tenant.adminToken()));
        assertThat(telemetry.get("deviceId").isNull()).isTrue();
        assertThat(telemetry.get("readings")).allSatisfy(r -> assertThat(r.get("available").asBoolean()).isFalse());
    }

    private static JsonNode reading(JsonNode telemetry, String name) {
        for (JsonNode reading : telemetry.get("readings")) {
            if (reading.get("name").asText().equals(name)) {
                return reading;
            }
        }
        throw new AssertionError("no reading " + name);
    }

    // ------------------------------------------------------------------------------------------ P3-7: events

    @Test
    void harshDrivingAndPowerUnplugAreRaisedAndCanBeAcknowledged() throws Exception {
        TenantFixture tenant = newTenant("Events");
        Fleet harsh = fleet(tenant, "FMC150", Map.of());
        Fleet unplug = fleet(tenant, "FMC920", Map.of());
        ingest(scenario(Scenario.HARSH_DRIVING, TrackerModel.FMC150, harsh.imei(), yesterday(8), 61));
        ingest(scenario(Scenario.POWER_UNPLUG, TrackerModel.FMC920, unplug.imei(), yesterday(8), 62));
        process(harsh.deviceId());
        process(unplug.deviceId());

        assertThat(eventsOf(harsh, "&type=HARSH_ACCELERATION")).hasSize(1);
        assertThat(eventsOf(harsh, "&type=HARSH_BRAKING")).hasSize(1);
        assertThat(eventsOf(harsh, "&type=HARSH_CORNERING")).hasSize(1);
        assertThat(eventsOf(harsh, "&type=HARSH_BRAKING").get(0).get("payload").get("value").asDouble()).isBetween(30.0, 70.0);

        JsonNode unplugged = eventsOf(unplug, "&type=POWER_UNPLUG");
        assertThat(unplugged).hasSize(1);
        assertThat(ChronoUnit.SECONDS.between(Instant.parse(unplugged.get(0).get("startTime").asText()),
                Instant.parse(unplugged.get(0).get("endTime").asText()))).isEqualTo(605);
        assertThat(tripsOf(unplug)).hasSize(2);

        // Acknowledging: dispatchers may, viewers may not; the first acknowledgement stands.
        long id = unplugged.get(0).get("id").asLong();
        String viewer = newUserToken(tenant, "VIEWER");
        String dispatcher = newUserToken(tenant, "DISPATCHER");
        assertThat(status(perform(post("/api/v1/events/" + id + "/acknowledge"), viewer))).isEqualTo(403);
        JsonNode acknowledged = body(perform(post("/api/v1/events/" + id + "/acknowledge"), dispatcher));
        assertThat(acknowledged.get("acknowledgedBy").isNull()).isFalse();
        JsonNode again = body(perform(post("/api/v1/events/" + id + "/acknowledge"), tenant.adminToken()));
        assertThat(again.get("acknowledgedBy").asLong()).isEqualTo(acknowledged.get("acknowledgedBy").asLong());
        assertThat(again.get("acknowledgedAt").asText()).isEqualTo(acknowledged.get("acknowledgedAt").asText());
        assertThat(eventsOf(unplug, "&unacknowledged=true")).isEmpty();
        assertThat(status(perform(get("/api/v1/events?type=NOT_A_TYPE"), tenant.adminToken()))).isEqualTo(400);
    }

    // --------------------------------------------------------------------------------------------- settings

    @Test
    void aClientsTripRulesApplyAndCanBeAppliedToThePast() throws Exception {
        Fleet fleet = fleet("FMC920");
        ingest(scenario(Scenario.IGNITION_CYCLES, TrackerModel.FMC920, fleet.imei(), yesterday(8), 71));
        process(fleet.deviceId());
        assertThat(tripsOf(fleet)).hasSize(3);

        // This client does not want trips under 15 km. Without "reprocess" only the future changes.
        String path = "/api/v1/platform/tenants/" + fleet.tenant().tenantId() + "/settings";
        JsonNode stored = body(perform(put(path), platformToken(), Map.of("tripMinDistanceM", 15_000)));
        assertThat(stored.get("tripMinDistanceM").asInt()).isEqualTo(15_000);
        assertThat(stored.get("tripGapS").isNull()).isTrue();
        assertThat(processor.process(fleet.deviceId()).outcome()).isEqualTo(DeviceProcessor.Outcome.IDLE);
        assertThat(tripsOf(fleet)).hasSize(3);

        body(perform(put(path + "?reprocess=true"), platformToken(), Map.of("tripMinDistanceM", 15_000)));
        assertThat(processor.process(fleet.deviceId()).rewound()).isTrue();
        assertThat(tripsOf(fleet)).as("each of the three is 12 km").isEmpty();

        assertThat(status(perform(put(path), platformToken(), Map.of("tripGapS", 5)))).isEqualTo(400);
        assertThat(status(perform(put(path), fleet.tenant().adminToken(), Map.of("tripGapS", 7_200)))).isEqualTo(403);
    }

    @Test
    void aTrackerWithoutIgnitionWiringCanBeReadByMovement() throws Exception {
        Fleet fleet = fleet("FMC920");
        // The ignition reading is there but always off; movement and speed are right.
        Instant t = yesterday(9);
        List<TelemetryRecord> records = new ArrayList<>();
        for (int i = 0; i <= 40; i++) {
            boolean moving = i > 0 && i < 40;
            records.add(record(fleet.imei(), t.plusSeconds(30L * i), false, moving, moving ? 60 : 0, -17.8 - i * 0.005));
        }
        ingest(records);
        process(fleet.deviceId());
        assertThat(tripsOf(fleet)).isEmpty();

        JsonNode device = body(perform(put("/api/v1/platform/devices/" + fleet.deviceId() + "/settings"), platformToken(),
                Map.of("ignitionSource", "MOVEMENT")));
        assertThat(device.get("ignitionSource").asText()).isEqualTo("MOVEMENT");
        assertThat(processor.process(fleet.deviceId()).rewound()).as("the change asks for the history to be derived again").isTrue();
        assertThat(tripsOf(fleet)).hasSize(1);
    }

    // ---------------------------------------------------------------------------------------------- tenancy

    /** A backdated assignment moves the positions; trips and events from then on follow them to the new client. */
    @Test
    void aBackdatedAssignmentMovesWhatWasDerivedToo() throws Exception {
        Fleet first = fleet("FMC150");
        ingest(day(first.imei()));
        process(first.deviceId());
        assertThat(tripsOf(first)).hasSize(5);
        // The first client acknowledges the afternoon's unknown-tag event.
        long acknowledged = eventsOf(first, "&type=UNKNOWN_TAG").get(0).get("id").asLong();
        body(perform(post("/api/v1/events/" + acknowledged + "/acknowledge"), first.tenant().adminToken()));

        // In fact the tracker had been moved to another client's vehicle at 10:00, in the middle of the long run.
        TenantFixture second = newTenant("Second owner");
        long vehicle = newVehicle(second, Map.of());
        body(perform(post("/api/v1/platform/devices/" + first.deviceId() + "/assign"), platformToken(), Map.of(
                "tenantId", second.tenantId(), "vehicleId", vehicle, "effectiveFrom", yesterday(10).toString())));
        assertThat(count("SELECT count(*) FROM processing_request WHERE device_id = ?", first.deviceId())).isEqualTo(1);
        assertThat(processor.process(first.deviceId()).rewound()).isTrue();

        // The first client keeps the morning and the part of the long run before 10:00.
        JsonNode kept = tripsOf(first);
        assertThat(kept).hasSize(4);
        assertThat(kept).allSatisfy(trip -> assertThat(Instant.parse(trip.get("endTime").asText())).isBefore(yesterday(10)));
        assertThat(kept.get(0).get("status").asText()).isEqualTo("CLOSED");
        assertThat(eventsOf(first, "")).allSatisfy(event ->
                assertThat(Instant.parse(event.get("startTime").asText())).isBefore(yesterday(10)));

        // The second client has the rest of the long run and the afternoon, as its own trips.
        Fleet moved = new Fleet(second, vehicle, first.deviceId(), first.imei());
        JsonNode gained = tripsOf(moved);
        assertThat(gained).hasSize(2);
        assertThat(gained).allSatisfy(trip -> assertThat(Instant.parse(trip.get("startTime").asText())).isAfterOrEqualTo(yesterday(10)));
        JsonNode unknown = eventsOf(moved, "&type=UNKNOWN_TAG");
        assertThat(unknown).hasSize(2);
        assertThat(unknown).as("the first client's acknowledgement does not travel").allSatisfy(event ->
                assertThat(event.get("acknowledgedAt").isNull()).isTrue());
        assertThat(count("SELECT count(*) FROM trip WHERE device_id = ? AND tenant_id = ? AND start_time >= ?",
                first.deviceId(), first.tenant().tenantId(), java.sql.Timestamp.from(yesterday(10)))).isZero();
        // The tags of the afternoon now exist for the second client.
        assertThat(body(perform(get("/api/v1/tags?unassigned=true"), second.adminToken()))).hasSize(2);
    }

    @Test
    void oneClientCannotSeeOrTouchAnothersTripsAndEvents() throws Exception {
        Fleet mine = fleet("FMC150");
        Fleet theirs = fleet("FMC150");
        ingest(scenario(Scenario.OVERSPEED, TrackerModel.FMC150, mine.imei(), yesterday(8), 81));
        ingest(scenario(Scenario.OVERSPEED, TrackerModel.FMC150, theirs.imei(), yesterday(8), 82));
        process(mine.deviceId());
        process(theirs.deviceId());
        String other = theirs.tenant().adminToken();
        long event = eventsOf(mine, "&type=OVERSPEED").get(0).get("id").asLong();

        assertThat(status(perform(get("/api/v1/vehicles/" + mine.vehicleId() + "/trips"), other))).isEqualTo(404);
        assertThat(status(perform(get("/api/v1/vehicles/" + mine.vehicleId() + "/telemetry"), other))).isEqualTo(404);
        assertThat(body(perform(get("/api/v1/events?vehicleId=" + mine.vehicleId()), other))).isEmpty();
        assertThat(body(perform(get("/api/v1/events"), other))).allSatisfy(e ->
                assertThat(e.get("vehicleId").asLong()).isEqualTo(theirs.vehicleId()));
        assertThat(status(perform(get("/api/v1/events/" + event), other))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/events/" + event + "/acknowledge"), other))).isEqualTo(404);
        assertThat(count("SELECT count(*) FROM event WHERE id = ? AND acknowledged_at IS NOT NULL", event)).isZero();
        assertThat(status(perform(post("/api/v1/platform/devices/" + mine.deviceId() + "/reprocess"), other))).isEqualTo(403);

        // Straight at the database as the API's role: only the current client's rows, and none without one.
        try (Connection c = DriverManager.getConnection(TestDatabase.url("ift"), "ift_app", TestDatabase.APP_PASSWORD)) {
            setTenant(c, null);
            assertThat(scalar(c, "SELECT count(*) FROM trip")).isZero();
            assertThat(scalar(c, "SELECT count(*) FROM event")).isZero();
            setTenant(c, theirs.tenant().tenantId());
            assertThat(scalar(c, "SELECT count(*) FROM trip")).isEqualTo(1);
            assertThat(scalar(c, "SELECT count(*) FROM trip WHERE device_id = " + mine.deviceId())).isZero();
            assertThat(scalar(c, "SELECT count(*) FROM event WHERE device_id = " + mine.deviceId())).isZero();
            // Only the columns the API needs can be written, and only in the client's own rows.
            try (Statement s = c.createStatement()) {
                assertThat(s.executeUpdate("UPDATE event SET acknowledged_at = now() WHERE device_id = " + mine.deviceId())).isZero();
                assertThat(s.executeUpdate("UPDATE trip SET driver_id = NULL WHERE device_id = " + mine.deviceId())).isZero();
            }
            assertRefused(c, "UPDATE trip SET distance_m = 1");
            assertRefused(c, "DELETE FROM event");
            assertRefused(c, "INSERT INTO event (tenant_id, device_id, type, start_time, generation) VALUES ("
                    + theirs.tenant().tenantId() + ", " + theirs.deviceId() + ", 'OFFLINE', now(), 0)");
            assertRefused(c, "SELECT count(*) FROM device_state");
            assertRefused(c, "SELECT count(*) FROM device_checkpoint");
            assertRefused(c, "SELECT count(*) FROM processing_request");
        }
    }

    private static void setTenant(Connection c, Long tenantId) throws Exception {
        try (PreparedStatement s = c.prepareStatement("SELECT set_config('app.tenant_id', ?, false)")) {
            s.setString(1, tenantId == null ? "" : tenantId.toString());
            s.execute();
        }
    }

    private static long scalar(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void assertRefused(Connection c, String sql) {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> {
            try (Statement s = c.createStatement()) {
                s.execute(sql);
            }
        }).as(sql).hasMessageContaining("permission denied");
    }

    // ----------------------------------------------------------------------------------------- the time line

    /** Sanity of the fixtures the tests above lean on: the day's three parts do not overlap. */
    @Test
    void theDayIsInOrder() {
        List<TelemetryRecord> records = day("356307040000008");
        List<TelemetryRecord> sorted = new ArrayList<>(records);
        sorted.sort(Comparator.comparing(TelemetryRecord::deviceTime));
        assertThat(records).isEqualTo(sorted);
        assertThat(records.getLast().deviceTime()).isBefore(Instant.now().truncatedTo(ChronoUnit.DAYS));
    }
}
