package com.intrafleettech.processing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.ingest.AvlRecordAdapter;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.ingest.TelemetrySink;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import com.intrafleettech.support.IntegrationTest;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The scenario suite (progress.md P3-8). Every scenario under {@code src/test/resources/scenarios} is three files:
 * <ul>
 *   <li>{@code <name>.scenario.json}: what it shows, the tracker model, vehicle and client settings;</li>
 *   <li>{@code <name>.positions.jsonl}: the recorded positions, one per line, in the order they arrive.
 *       {@code "batch"} groups them into deliveries; the processor runs after each delivery;</li>
 *   <li>{@code <name>.expected.json}: the trips and events the client must then see through the API.</li>
 * </ul>
 * For each scenario the positions are stored, processed and compared; then everything is derived again from
 * nothing and must come out the same, ids included.
 *
 * <p>The files are data, not code: the suite does not need the simulator to run. To add a scenario, add it to
 * {@link #RECORDINGS} (or drop in files recorded from a real tracker) and run
 * {@code mvn test -pl app -am -Dtest=ScenarioSuiteTest -Dift.scenarios.record=true}, which rewrites the files from
 * what the engine produces now. Read the diff of the expected files before committing it: that diff is the review.
 */
class ScenarioSuiteTest extends IntegrationTest {

    private static final String DIR = "scenarios";
    private static final Instant ASSIGNED_FROM = Instant.parse("2026-01-01T00:00:00Z");
    /** What differs from run to run, or is the same for every row. */
    private static final List<String> NOT_COMPARED = List.of("id", "vehicleId", "deviceId", "driverId", "driverName",
            "acknowledgedBy", "acknowledgedAt");

    @Autowired
    private TelemetrySink sink;
    @Autowired
    private DeviceProcessor processor;

    // ------------------------------------------------------------------------------------------- running

    @TestFactory
    @DisabledIfSystemProperty(named = "ift.scenarios.record", matches = "true")
    List<DynamicTest> scenarios() throws Exception {
        Resource[] found = new PathMatchingResourcePatternResolver().getResources("classpath:" + DIR + "/*.scenario.json");
        assertThat(found).as("recorded scenarios").hasSizeGreaterThanOrEqualTo(RECORDINGS.size());
        List<DynamicTest> tests = new ArrayList<>();
        for (Resource resource : found) {
            String name = resource.getFilename().replace(".scenario.json", "");
            tests.add(DynamicTest.dynamicTest(name, () -> {
                JsonNode scenario = read(name + ".scenario.json");
                JsonNode expected = read(name + ".expected.json");
                assertThat(run(name, scenario, positions(name)).toPrettyString())
                        .as(scenario.get("description").asText()).isEqualTo(expected.toPrettyString());
            }));
        }
        return tests;
    }

    /** Stores and processes the scenario for a new client; returns what that client sees. */
    private JsonNode run(String name, JsonNode scenario, List<ObjectNode> lines) throws Exception {
        TenantFixture tenant = newTenant("Scenario " + name);
        String platform = platformToken();
        if (scenario.hasNonNull("clientSettings")) {
            body(perform(put("/api/v1/platform/tenants/" + tenant.tenantId() + "/settings"), platform, scenario.get("clientSettings")));
        }
        ObjectNode vehicleRequest = scenario.hasNonNull("vehicle") ? scenario.get("vehicle").deepCopy() : json.createObjectNode();
        vehicleRequest.put("regNo", "SN" + unique());
        long vehicle = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), vehicleRequest)).get("id").asLong();
        String imei = newImei();
        long device = body(perform(post("/api/v1/platform/devices"), platform,
                Map.of("imei", imei, "model", scenario.get("model").asText()))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform, Map.of(
                "tenantId", tenant.tenantId(), "vehicleId", vehicle, "effectiveFrom", ASSIGNED_FROM.toString(),
                "confirmLongBackdate", true)));

        // Delivery by delivery, in the order of the file.
        Map<Integer, List<TelemetryRecord>> deliveries = new TreeMap<>();
        for (ObjectNode line : lines) {
            deliveries.computeIfAbsent(line.path("batch").asInt(0), b -> new ArrayList<>()).add(toRecord(imei, line));
        }
        for (List<TelemetryRecord> delivery : deliveries.values()) {
            TelemetrySink.Result stored = sink.ingest(delivery, null, null, null);
            assertThat(stored.inserted()).as("positions stored").isEqualTo(delivery.size());
            processor.process(device, true);
        }
        JsonNode seen = seen(tenant, vehicle);

        // Derived again from nothing: the same rows, the same ids.
        String trips = rows("trip", device);
        String events = rows("event", device);
        processor.request(device, null, "scenario suite");
        DeviceProcessor.Result again = processor.process(device);
        assertThat(again.rewound()).isTrue();
        assertThat(again.positions()).isEqualTo(lines.size());
        assertThat(rows("trip", device)).as("trips after deriving everything again").isEqualTo(trips);
        assertThat(rows("event", device)).as("events after deriving everything again").isEqualTo(events);
        return seen;
    }

    private JsonNode seen(TenantFixture tenant, long vehicle) throws Exception {
        String range = "from=2026-01-01T00:00:00Z&to=2027-01-01T00:00:00Z&limit=2000";
        ObjectNode seen = json.createObjectNode();
        seen.set("trips", comparable(body(perform(get("/api/v1/vehicles/" + vehicle + "/trips?" + range), tenant.adminToken()))));
        seen.set("events", comparable(body(perform(
                get("/api/v1/events?vehicleId=" + vehicle + "&includeMerged=true&" + range), tenant.adminToken()))));
        return seen;
    }

    /** Oldest first, without the fields that differ from run to run. */
    private ArrayNode comparable(JsonNode rows) {
        List<ObjectNode> sorted = new ArrayList<>();
        for (JsonNode row : rows) {
            ObjectNode copy = row.deepCopy();
            copy.remove(NOT_COMPARED);
            sorted.add(copy);
        }
        sorted.sort(Comparator.comparing((ObjectNode row) -> Instant.parse(row.get("startTime").asText()))
                .thenComparing(row -> row.path("type").asText("")));
        return json.createArrayNode().addAll(sorted);
    }

    private String rows(String table, long device) {
        return systemDb.jdbc().sql("SELECT COALESCE(jsonb_agg(to_jsonb(t) - 'generation' - 'updated_at' ORDER BY start_time, id), "
                + "'[]'::jsonb)::text FROM " + table + " t WHERE device_id = ?").param(1, device).query(String.class).single();
    }

    private TelemetryRecord toRecord(String imei, ObjectNode line) {
        Map<String, Object> readings = json.convertValue(line.get("readings"), new TypeReference<LinkedHashMap<String, Object>>() {
        });
        return new TelemetryRecord(imei, Instant.parse(line.get("t").asText()), Instant.now(),
                line.hasNonNull("lat") ? line.get("lat").asDouble() : null,
                line.hasNonNull("lon") ? line.get("lon").asDouble() : null,
                line.hasNonNull("alt") ? line.get("alt").asInt() : null,
                line.get("speed").asDouble(),
                line.hasNonNull("course") ? line.get("course").asInt() : null,
                line.hasNonNull("sat") ? line.get("sat").asInt() : null,
                line.get("fix").asBoolean(), line.path("event").asInt(0),
                line.hasNonNull("prio") ? line.get("prio").asInt() : null,
                readings, TelemetryRecord.Source.OWN_GATEWAY, null);
    }

    private JsonNode read(String file) throws Exception {
        try (InputStream in = resource(file)) {
            return json.readTree(in);
        }
    }

    private List<ObjectNode> positions(String name) throws Exception {
        List<ObjectNode> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resource(name + ".positions.jsonl"), StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!line.isBlank()) {
                    lines.add((ObjectNode) json.readTree(line));
                }
            }
        }
        return lines;
    }

    private static InputStream resource(String file) {
        InputStream in = ScenarioSuiteTest.class.getResourceAsStream("/" + DIR + "/" + file);
        if (in == null) {
            throw new AssertionError("Missing scenario file " + DIR + "/" + file);
        }
        return in;
    }

    // ----------------------------------------------------------------------------------------- recording

    /**
     * @param edit applied to the simulator's records, in time order, before they are written: drops records, changes
     *             readings, or sets "batch" to say in which delivery a record arrives
     */
    private record Recording(String name, String description, TrackerModel model, List<Part> parts, Map<String, Object> vehicle,
                             Map<String, Object> clientSettings, UnaryOperator<List<ObjectNode>> edit) {
    }

    private record Part(Scenario scenario, String start, long seed) {
    }

    private static Recording recording(String name, String description, TrackerModel model, Scenario scenario) {
        return new Recording(name, description, model, List.of(new Part(scenario, "2026-11-02T04:00:00Z", name.hashCode())),
                Map.of(), Map.of(), lines -> lines);
    }

    private static Recording with(Recording r, Map<String, Object> vehicle, Map<String, Object> clientSettings) {
        return new Recording(r.name(), r.description(), r.model(), r.parts(), vehicle, clientSettings, r.edit());
    }

    private static Recording edited(Recording r, UnaryOperator<List<ObjectNode>> edit) {
        return new Recording(r.name(), r.description(), r.model(), r.parts(), r.vehicle(), r.clientSettings(), edit);
    }

    private static Instant time(ObjectNode line) {
        return Instant.parse(line.get("t").asText());
    }

    /** The records between {@code from} and {@code to} after the first one (to exclusive). */
    private static boolean within(List<ObjectNode> lines, ObjectNode line, Duration from, Duration to) {
        Duration at = Duration.between(time(lines.getFirst()), time(line));
        return at.compareTo(from) >= 0 && at.compareTo(to) < 0;
    }

    private static void setIgnition(ObjectNode line, boolean on) {
        ((ObjectNode) line.get("readings")).put("ignition", on);
    }

    private static final List<Recording> RECORDINGS = List.of(
            recording("short-hops",
                    "Three 12 km trips, each ended by ignition off and ten minutes parked: three closed trips, "
                            + "distance from the tracker's odometer.",
                    TrackerModel.FMC920, Scenario.IGNITION_CYCLES),
            recording("long-haul-fuel-stop",
                    "Harare to Mutare with a 30-minute stop half-way, engine running: one trip, the stop counted as "
                            + "idling, distance from the vehicle's own mileage (CAN). The ignition never goes off, so the "
                            + "trip is still open at the last record.",
                    TrackerModel.FMC150, Scenario.NORMAL),
            edited(recording("fuel-stop-engine-off",
                            "The same run, but the engine is switched off for the 30-minute stop: two trips.",
                            TrackerModel.FMC920, Scenario.NORMAL),
                    lines -> {
                        for (ObjectNode line : lines) {
                            if (line.get("speed").asDouble() == 0 && line != lines.getFirst()
                                    && !line.get("readings").path("movement").asBoolean()) {
                                setIgnition(line, false);
                            }
                        }
                        return lines;
                    }),
            edited(recording("ignition-flicker",
                            "The ignition reading drops for one record (30 s) at speed and returns: still one trip.",
                            TrackerModel.FMC920, Scenario.OVERSPEED),
                    lines -> {
                        setIgnition(lines.get(20), false);
                        return lines;
                    }),
            edited(recording("coverage-gap-mid-trip",
                            "Twenty minutes of records are lost for good in the middle of a trip: one trip, the distance "
                                    + "of the gap taken from the odometer.",
                            TrackerModel.FMC920, Scenario.OVERSPEED),
                    lines -> lines.stream().filter(line ->
                            !within(lines, line, Duration.ofMinutes(20), Duration.ofMinutes(40))).toList()),
            edited(recording("silence-splits-trip",
                            "Ninety minutes without a record in the middle of a trip, longer than the one hour a trip "
                                    + "survives: the trip ends at the last record before the silence and a new one starts after it.",
                            TrackerModel.FMC920, Scenario.OVERSPEED),
                    lines -> lines.stream().filter(line ->
                            !within(lines, line, Duration.ofMinutes(20), Duration.ofMinutes(110))).toList()),
            edited(new Recording("backlog-a-day-late",
                            "Day one (three short trips) is uploaded after day two (a long run with an overspeed) has "
                                    + "already been processed: the result is the same as if it had arrived in order.",
                            TrackerModel.FMC150,
                            List.of(new Part(Scenario.IGNITION_CYCLES, "2026-11-02T05:00:00Z", 101),
                                    new Part(Scenario.OVERSPEED, "2026-11-03T05:00:00Z", 102)),
                            Map.of(), Map.of(), null),
                    lines -> {
                        List<ObjectNode> arrival = new ArrayList<>();
                        Instant dayTwo = Instant.parse("2026-11-03T00:00:00Z");
                        for (ObjectNode line : lines) {
                            if (!time(line).isBefore(dayTwo)) {
                                arrival.add(line);
                            }
                        }
                        for (ObjectNode line : lines) {
                            if (time(line).isBefore(dayTwo)) {
                                arrival.add(line.put("batch", 1));
                            }
                        }
                        return arrival;
                    }),
            edited(recording("backlog-mid-trip",
                            "Coverage is lost for forty minutes in the middle of a trip; the tracker stores the records "
                                    + "and sends them, newest first, once it is back. The trip and the overspeed inside the "
                                    + "lost stretch come out as if nothing had happened.",
                            TrackerModel.FMC150, Scenario.OVERSPEED),
                    lines -> {
                        List<ObjectNode> live = new ArrayList<>();
                        List<ObjectNode> stored = new ArrayList<>();
                        for (ObjectNode line : lines) {
                            (within(lines, line, Duration.ofMinutes(50), Duration.ofMinutes(90)) ? stored : live).add(line);
                        }
                        List<ObjectNode> arrival = new ArrayList<>(live);
                        for (ObjectNode line : stored.reversed()) {
                            arrival.add(line.put("batch", 1));
                        }
                        return arrival;
                    }),
            recording("overspeed-tracker-and-server",
                    "A two-minute burst at about 120 km/h, reported by the tracker (AVL 255) and seen in the speeds: "
                            + "one overspeed event that carries the tracker's report; the tracker's own row is kept, "
                            + "marked as merged.",
                    TrackerModel.FMC150, Scenario.OVERSPEED),
            with(recording("overspeed-vehicle-limit",
                            "A vehicle limited to 70 km/h cruising at about 80: overspeed against the vehicle's limit, "
                                    + "ended by the fuel stop. The tracker, set to 100, reports nothing.",
                            TrackerModel.FMC920, Scenario.NORMAL),
                    Map.of("speedLimitKmh", 70), Map.of()),
            with(recording("overspeed-client-limit",
                            "The client's default limit is 110 km/h: the burst at about 120 is still an overspeed, "
                                    + "against 110.",
                            TrackerModel.FMC920, Scenario.OVERSPEED),
                    Map.of(), Map.of("defaultSpeedLimitKmh", 110)),
            with(recording("driver-tags",
                            "Tag A at ignition on, tag B after a stop half-way, on a vehicle that requires a tag: one "
                                    + "trip, attributed to the last tag; both tags are unknown to the client, so each "
                                    + "raises an unknown-tag event; no missing-tag event.",
                            TrackerModel.FMC150, Scenario.DRIVER_TAGS),
                    Map.of("requiresDriverTag", true), Map.of()),
            with(recording("no-driver-tag",
                            "Three short trips without a tag on a vehicle that requires one: a missing-tag event for each.",
                            TrackerModel.FMC150, Scenario.IGNITION_CYCLES),
                    Map.of("requiresDriverTag", true), Map.of()),
            recording("harsh-driving",
                    "One trip with a harsh acceleration, a harsh braking and a harsh cornering reported by the tracker "
                            + "(AVL 253/254).",
                    TrackerModel.FMC150, Scenario.HARSH_DRIVING),
            recording("power-unplug",
                    "Between two trips the tracker is unplugged from the vehicle's supply for ten minutes (AVL 252): one "
                            + "event from the unplugging to the plugging back.",
                    TrackerModel.FMC920, Scenario.POWER_UNPLUG),
            recording("no-fix-stretch",
                    "Ten minutes of driving without a GPS fix: the trip goes on, and the distance, taken from the "
                            + "odometer, has no hole.",
                    TrackerModel.FMC920, Scenario.NO_FIX),
            with(recording("short-trips-not-wanted",
                            "A client that does not want trips under 15 km: the three 12 km trips are not recorded.",
                            TrackerModel.FMC920, Scenario.IGNITION_CYCLES),
                    Map.of(), Map.of("tripMinDistanceM", 15_000)));

    /**
     * Rewrites the scenario files from the simulator and from what the engine produces now.
     * Run from {@code backend/app}, which is where Maven runs the tests.
     */
    @Test
    @EnabledIfSystemProperty(named = "ift.scenarios.record", matches = "true")
    void record() throws Exception {
        Path dir = Path.of("src", "test", "resources", DIR);
        Files.createDirectories(dir);
        Route route = Route.classpath("harare-mutare");
        for (Recording recording : RECORDINGS) {
            List<ObjectNode> lines = new ArrayList<>();
            for (Part part : recording.parts()) {
                for (AvlRecord record : ScenarioGenerator.generate(part.scenario(), recording.model(), route,
                        Instant.parse(part.start()), 30, part.seed())) {
                    lines.add(toLine(AvlRecordAdapter.toRecord("0", record, Instant.EPOCH, TelemetryRecord.Source.OWN_GATEWAY, null)));
                }
            }
            lines = recording.edit().apply(lines);

            ObjectNode scenario = json.createObjectNode();
            scenario.put("description", recording.description());
            scenario.put("model", recording.model().name());
            if (!recording.vehicle().isEmpty()) {
                scenario.set("vehicle", json.valueToTree(recording.vehicle()));
            }
            if (!recording.clientSettings().isEmpty()) {
                scenario.set("clientSettings", json.valueToTree(recording.clientSettings()));
            }
            StringBuilder positions = new StringBuilder();
            for (ObjectNode line : lines) {
                positions.append(json.writeValueAsString(line)).append('\n');
            }
            JsonNode expected = run(recording.name(), scenario, lines);
            Files.writeString(dir.resolve(recording.name() + ".scenario.json"), scenario.toPrettyString() + "\n");
            Files.writeString(dir.resolve(recording.name() + ".positions.jsonl"), positions);
            Files.writeString(dir.resolve(recording.name() + ".expected.json"), expected.toPrettyString() + "\n");
        }
    }

    private ObjectNode toLine(TelemetryRecord record) {
        ObjectNode line = json.createObjectNode();
        line.put("t", record.deviceTime().toString());
        line.put("lat", record.lat());
        line.put("lon", record.lon());
        line.put("alt", record.altitudeM());
        line.put("speed", record.speedKmh());
        line.put("course", record.courseDeg());
        line.put("sat", record.satellites());
        line.put("fix", record.fixValid());
        line.put("event", record.eventIoId());
        line.put("prio", record.priority());
        line.set("readings", json.valueToTree(record.readings()));
        return line;
    }
}
