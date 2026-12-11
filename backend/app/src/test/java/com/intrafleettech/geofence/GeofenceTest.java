package com.intrafleettech.geofence;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.support.FleetTestSupport;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Sites and visits against the real database (progress.md Phase 8, item 4): a truck drives from a depot to a
 * customer's yard, and the visits, the place names on the trip and the effect of changing or removing a site are
 * read back through the client API.
 */
class GeofenceTest extends FleetTestSupport {

    private static final double LON = 31.05;
    private static final double DEPOT_LAT = -17.80;
    /** 5.5 km north of the depot. */
    private static final double YARD_LAT = -17.75;

    private static Map<String, Object> depot(String name) {
        return Map.of("name", name, "category", "DEPOT", "shape", "CIRCLE", "centerLat", DEPOT_LAT, "centerLon", LON,
                "radiusM", 200, "applyFrom", Instant.now().minus(1, ChronoUnit.DAYS).toString());
    }

    /** A square of about 660 m around the yard. */
    private static Map<String, Object> yard(String name) {
        double d = 0.003;
        return Map.of("name", name, "category", "CUSTOMER", "shape", "POLYGON", "points", List.of(
                        List.of(YARD_LAT - d, LON - d), List.of(YARD_LAT - d, LON + d), List.of(YARD_LAT + d, LON + d),
                        List.of(YARD_LAT + d, LON - d)),
                "applyFrom", Instant.now().minus(1, ChronoUnit.DAYS).toString());
    }

    /** Ignition on at the depot, eleven minutes' drive north to the yard, ignition off there. */
    private static List<TelemetryRecord> run(String imei, Instant start) {
        List<TelemetryRecord> records = new ArrayList<>();
        records.add(at(imei, start, DEPOT_LAT, LON, true, 0));
        records.add(at(imei, start.plusSeconds(30), DEPOT_LAT, LON, true, 35));
        for (int step = 1; step <= 19; step++) {
            records.add(at(imei, start.plusSeconds(30 + 30L * step), DEPOT_LAT + (YARD_LAT - DEPOT_LAT) * step / 19, LON, true, 35));
        }
        records.add(at(imei, start.plusSeconds(630), YARD_LAT, LON, true, 0));
        records.add(at(imei, start.plusSeconds(660), YARD_LAT, LON, false, 0));
        records.add(at(imei, start.plusSeconds(1_100), YARD_LAT, LON, false, 0));
        return records;
    }

    private JsonNode visits(Fleet fleet, String query) throws Exception {
        return body(perform(get("/api/v1/geofences/visits?" + query), fleet.tenant().adminToken()));
    }

    private String visitRows(long deviceId) {
        return systemDb.jdbc().sql("""
                SELECT COALESCE(jsonb_agg(to_jsonb(v) - 'generation' - 'updated_at' ORDER BY enter_time, geofence_id), '[]'::jsonb)::text
                FROM geofence_visit v WHERE device_id = ?""").param(1, deviceId).query(String.class).single();
    }

    @Test
    void aDriveFromTheDepotToTheYardGivesTwoVisitsAndNamesTheTrip() throws Exception {
        Fleet fleet = fleet(newTenant("Sites"));
        String token = fleet.tenant().adminToken();
        long depot = body(perform(post("/api/v1/geofences"), token, depot("Harare depot"))).get("id").asLong();
        long yard = body(perform(post("/api/v1/geofences"), token, yard("Customer yard"))).get("id").asLong();
        // The backdated sites asked for the tracker to be gone through again; there is nothing yet.
        process(fleet.deviceId());

        Instant start = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        ingest(run(fleet.imei(), start));
        process(fleet.deviceId());

        JsonNode all = visits(fleet, "");
        assertThat(all).hasSize(2);
        JsonNode atYard = all.get(0);
        JsonNode atDepot = all.get(1);
        assertThat(atDepot.get("geofenceId").asLong()).isEqualTo(depot);
        assertThat(atDepot.get("geofenceName").asText()).isEqualTo("Harare depot");
        assertThat(atDepot.get("regNo").asText()).isEqualTo(fleet.regNo());
        assertThat(Instant.parse(atDepot.get("enterTime").asText())).isEqualTo(start);
        assertThat(Instant.parse(atDepot.get("exitTime").asText())).as("the first fix clear of the depot")
                .isEqualTo(start.plusSeconds(60));
        assertThat(atYard.get("geofenceId").asLong()).isEqualTo(yard);
        assertThat(atYard.get("exitTime").isNull()).as("still at the yard").isTrue();

        // The same, asked for by site and as "who is there now".
        assertThat(visits(fleet, "geofenceId=" + depot)).hasSize(1);
        assertThat(visits(fleet, "open=true")).hasSize(1);
        JsonNode sites = body(perform(get("/api/v1/geofences"), token));
        assertThat(sites).hasSize(2);
        for (JsonNode site : sites) {
            assertThat(site.get("insideNow").asInt()).isEqualTo(site.get("id").asLong() == yard ? 1 : 0);
        }

        // The trip is named by the sites it ran between.
        JsonNode trips = body(perform(get("/api/v1/trips"), token));
        assertThat(trips).hasSize(1);
        assertThat(trips.get(0).get("startPlace").asText()).isEqualTo("Harare depot");
        assertThat(trips.get(0).get("endPlace").asText()).isEqualTo("Customer yard");
        JsonNode detail = body(perform(get("/api/v1/trips/" + trips.get(0).get("id").asLong()), token));
        assertThat(detail.get("trip").get("endPlace").asText()).isEqualTo("Customer yard");

        // Deriving everything again from the first position gives the same visits in the same rows.
        String before = visitRows(fleet.deviceId());
        processor.request(fleet.deviceId(), null, "test");
        assertThat(process(fleet.deviceId()).rewound()).isTrue();
        assertThat(visitRows(fleet.deviceId())).isEqualTo(before);
    }

    @Test
    void aNewSiteCountsFromNowUnlessItIsBackdated() throws Exception {
        Fleet fleet = fleet(newTenant("Sites from now"));
        String token = fleet.tenant().adminToken();
        Instant start = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        ingest(run(fleet.imei(), start));
        process(fleet.deviceId());

        Map<String, Object> fromNow = new java.util.HashMap<>(depot("Depot"));
        fromNow.remove("applyFrom");
        long site = body(perform(post("/api/v1/geofences"), token, fromNow)).get("id").asLong();
        assertThat(count("SELECT count(*) FROM processing_request WHERE device_id = ?", fleet.deviceId()))
                .as("a site that counts from now needs nothing gone through again").isZero();
        process(fleet.deviceId());
        assertThat(visits(fleet, "")).isEmpty();

        // Renaming it changes nothing that was derived.
        Map<String, Object> renamed = new java.util.HashMap<>(fromNow);
        renamed.put("name", "Main depot");
        assertThat(body(perform(put("/api/v1/geofences/" + site), token, renamed)).get("name").asText()).isEqualTo("Main depot");
        assertThat(count("SELECT count(*) FROM processing_request WHERE device_id = ?", fleet.deviceId())).isZero();

        // The same place, backdated: the morning's stay at the depot is found.
        perform(delete("/api/v1/geofences/" + site), token);
        body(perform(post("/api/v1/geofences"), token, depot("Depot again")));
        assertThat(process(fleet.deviceId()).rewound()).isTrue();
        assertThat(visits(fleet, "")).hasSize(1);
    }

    @Test
    void changingAShapeGoesThroughThePositionsAgain() throws Exception {
        Fleet fleet = fleet(newTenant("Site shapes"));
        String token = fleet.tenant().adminToken();
        long depot = body(perform(post("/api/v1/geofences"), token, depot("Depot"))).get("id").asLong();
        Instant start = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        ingest(run(fleet.imei(), start));
        process(fleet.deviceId());
        assertThat(visits(fleet, "")).hasSize(1);

        // The depot turns out to be a kilometre further east: the truck was never there.
        Map<String, Object> moved = new java.util.HashMap<>(depot("Depot"));
        moved.put("centerLon", LON + 0.01);
        body(perform(put("/api/v1/geofences/" + depot), token, moved));
        assertThat(process(fleet.deviceId()).rewound()).isTrue();
        assertThat(visits(fleet, "")).isEmpty();

        // And back, grown to reach half-way up the road: one visit again, and it lasts longer than before.
        Map<String, Object> grown = new java.util.HashMap<>(depot("Depot"));
        grown.put("radiusM", 2_000);
        body(perform(put("/api/v1/geofences/" + depot), token, grown));
        process(fleet.deviceId());
        JsonNode visit = visits(fleet, "").get(0);
        assertThat(Instant.parse(visit.get("exitTime").asText())).isAfter(start.plusSeconds(200));
    }

    @Test
    void removingASiteKeepsItsVisitsAndEndsTheStayInProgress() throws Exception {
        Fleet fleet = fleet(newTenant("Site removal"));
        String token = fleet.tenant().adminToken();
        body(perform(post("/api/v1/geofences"), token, depot("Depot")));
        long yard = body(perform(post("/api/v1/geofences"), token, yard("Yard"))).get("id").asLong();
        Instant start = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        ingest(run(fleet.imei(), start));
        process(fleet.deviceId());

        assertThat(status(perform(delete("/api/v1/geofences/" + yard), token))).isEqualTo(204);
        assertThat(status(perform(delete("/api/v1/geofences/" + yard), token))).isEqualTo(404);
        assertThat(body(perform(get("/api/v1/geofences"), token))).hasSize(1);
        JsonNode kept = visits(fleet, "geofenceId=" + yard);
        assertThat(kept).hasSize(1);
        assertThat(kept.get(0).get("removed").asBoolean()).isTrue();
        assertThat(visits(fleet, "open=true")).as("nobody is 'at' a removed site").isEmpty();
        // The name is free again.
        body(perform(post("/api/v1/geofences"), token, yard("Yard")));

        // The truck is still parked there; its next record ends the old stay at the moment the site was removed.
        ingest(List.of(at(fleet.imei(), Instant.now().plusSeconds(5), YARD_LAT, LON, false, 0)));
        process(fleet.deviceId());
        JsonNode ended = visits(fleet, "geofenceId=" + yard).get(0);
        assertThat(Instant.parse(ended.get("exitTime").asText())).isBetween(Instant.now().minusSeconds(120), Instant.now().plusSeconds(5));
    }

    @Test
    void sitesAreCheckedAndOnlyStaffOfTheClientChangeThem() throws Exception {
        TenantFixture tenant = newTenant("Site rules");
        String token = tenant.adminToken();
        String viewer = newUserToken(tenant, "VIEWER");
        assertThat(status(perform(post("/api/v1/geofences"), viewer, depot("Depot")))).isEqualTo(403);
        long depot = body(perform(post("/api/v1/geofences"), newUserToken(tenant, "DISPATCHER"), depot("Depot"))).get("id").asLong();
        assertThat(body(perform(get("/api/v1/geofences"), viewer))).hasSize(1);
        assertThat(status(perform(put("/api/v1/geofences/" + depot), viewer, depot("Depot")))).isEqualTo(403);
        assertThat(status(perform(delete("/api/v1/geofences/" + depot), viewer))).isEqualTo(403);

        assertThat(status(perform(post("/api/v1/geofences"), token, depot("depot")))).as("same name, other case").isEqualTo(409);
        Map<String, Object> bad = new java.util.HashMap<>(depot("Too small"));
        bad.put("radiusM", 5);
        assertThat(status(perform(post("/api/v1/geofences"), token, bad))).isEqualTo(400);
        bad = new java.util.HashMap<>(depot("Nowhere"));
        bad.put("centerLat", 95.0);
        assertThat(status(perform(post("/api/v1/geofences"), token, bad))).isEqualTo(400);
        bad = new java.util.HashMap<>(depot("Future"));
        bad.put("applyFrom", Instant.now().plus(1, ChronoUnit.DAYS).toString());
        assertThat(status(perform(post("/api/v1/geofences"), token, bad))).isEqualTo(400);
        assertThat(status(perform(post("/api/v1/geofences"), token, Map.of("name", "Line", "shape", "POLYGON",
                "points", List.of(List.of(-17.8, 31.0), List.of(-17.8, 31.1)))))).as("two corners").isEqualTo(400);
        assertThat(status(perform(post("/api/v1/geofences"), token, Map.of("name", "Flat", "shape", "POLYGON",
                "points", List.of(List.of(-17.8, 31.0), List.of(-17.8, 31.01), List.of(-17.8, 31.02)))))).as("no area").isEqualTo(400);
        assertThat(status(perform(post("/api/v1/geofences"), token, Map.of("name", "Country", "shape", "POLYGON",
                "points", List.of(List.of(-17.0, 29.0), List.of(-17.0, 33.0), List.of(-21.0, 31.0)))))).as("too large").isEqualTo(400);
        assertThat(status(perform(post("/api/v1/geofences"), token, Map.of("name", "Odd", "shape", "HEXAGON")))).isEqualTo(400);
        assertThat(status(perform(post("/api/v1/geofences"), token, Map.of("name", "Kind", "shape", "CIRCLE",
                "centerLat", DEPOT_LAT, "centerLon", LON, "radiusM", 100, "category", "CASTLE")))).isEqualTo(400);
    }

    @Test
    void aClientSeesAndChangesOnlyItsOwnSites() throws Exception {
        Fleet mine = fleet(newTenant("Sites A"));
        TenantFixture other = newTenant("Sites B");
        long depot = body(perform(post("/api/v1/geofences"), mine.tenant().adminToken(), depot("Depot"))).get("id").asLong();
        ingest(run(mine.imei(), Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS)));
        process(mine.deviceId());
        assertThat(visits(mine, "")).hasSize(1);

        String theirs = other.adminToken();
        assertThat(body(perform(get("/api/v1/geofences"), theirs))).isEmpty();
        assertThat(body(perform(get("/api/v1/geofences/visits"), theirs))).isEmpty();
        assertThat(body(perform(get("/api/v1/geofences/visits?geofenceId=" + depot), theirs))).isEmpty();
        assertThat(body(perform(get("/api/v1/geofences/visits?vehicleId=" + mine.vehicleId()), theirs))).isEmpty();
        assertThat(status(perform(put("/api/v1/geofences/" + depot), theirs, depot("Taken")))).isEqualTo(404);
        assertThat(status(perform(delete("/api/v1/geofences/" + depot), theirs))).isEqualTo(404);
        // The other client may use the same name for its own site, and its site does not name my trips.
        body(perform(post("/api/v1/geofences"), theirs, depot("Depot")));
        assertThat(body(perform(get("/api/v1/geofences"), mine.tenant().adminToken()))).hasSize(1);
        assertThat(status(perform(get("/api/v1/geofences"), null))).isEqualTo(401);
    }
}
