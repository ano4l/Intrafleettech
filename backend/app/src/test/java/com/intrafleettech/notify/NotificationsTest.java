package com.intrafleettech.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.fleet.LiveStreamController;
import com.intrafleettech.ingest.TelemetryRecord;
import com.intrafleettech.processing.OfflineCheck;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.support.FleetTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Alerts against the real database (progress.md Phase 8, item 4): what a truck does becomes events and visits,
 * the dispatcher matches them against the client's rules, and each user reads the alerts meant for them.
 */
class NotificationsTest extends FleetTestSupport {

    private static final double LON = 31.05;
    private static final double DEPOT_LAT = -17.80;
    /** 5.5 km north of the depot. */
    private static final double YARD_LAT = -17.75;

    @Autowired
    private NotificationDispatcher dispatcher;
    @Autowired
    private OfflineCheck offline;

    private record Sites(Fleet fleet, String admin, long depot, long yard) {
    }

    private static Map<String, Object> site(String name, double lat) {
        return Map.of("name", name, "category", "DEPOT", "shape", "CIRCLE", "centerLat", lat, "centerLon", LON,
                "radiusM", 200, "applyFrom", Instant.now().minus(1, ChronoUnit.DAYS).toString());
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

    private Sites sites(String name) throws Exception {
        Fleet fleet = fleet(newTenant(name));
        String admin = fleet.tenant().adminToken();
        long depot = body(perform(post("/api/v1/geofences"), admin, site("Harare depot", DEPOT_LAT))).get("id").asLong();
        long yard = body(perform(post("/api/v1/geofences"), admin, site("Customer yard", YARD_LAT))).get("id").asLong();
        // The backdated sites asked for the tracker to be gone through again; there is nothing yet.
        process(fleet.deviceId());
        return new Sites(fleet, admin, depot, yard);
    }

    /** The drive, half an hour ago, processed and matched. */
    private void drive(Fleet fleet) {
        driveUnmatched(fleet);
        dispatch();
    }

    /** The drive stored and processed, its events and visits still in the queue. */
    private void driveUnmatched(Fleet fleet) {
        // In a test the rules are made a moment before the drive that happened "half an hour ago".
        systemDb.jdbc().sql("UPDATE notify_rule SET active_from = now() - interval '3 days' WHERE tenant_id = ?")
                .param(1, fleet.tenant().tenantId()).update();
        ingest(run(fleet.imei(), Instant.now().minus(30, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)));
        process(fleet.deviceId());
    }

    private void dispatch() {
        while (dispatcher.dispatch(500) == 500) {
            // until the queue is empty
        }
    }

    private long rule(String token, Map<String, Object> request) throws Exception {
        return body(perform(post("/api/v1/alerts/rules"), token, request)).get("id").asLong();
    }

    private JsonNode alerts(String token) throws Exception {
        return body(perform(get("/api/v1/alerts"), token));
    }

    private List<String> told(String token) throws Exception {
        List<String> told = new ArrayList<>();
        for (JsonNode alert : alerts(token).get("items")) {
            JsonNode site = alert.get("data").get("site");
            told.add(alert.get("kind").asText() + (site == null ? "" : " " + site.asText()));
        }
        return told;
    }

    @Test
    void aNewClientStartsWithTheAlertsNobodyShouldHaveToAskFor() throws Exception {
        TenantFixture tenant = newTenant("Alert defaults");
        JsonNode rules = body(perform(get("/api/v1/alerts/rules"), tenant.adminToken()));
        assertThat(rules).hasSize(3);
        assertThat(rules.findValuesAsText("kind")).containsExactlyInAnyOrder("OVERSPEED", "TRACKER_SILENT", "POWER_UNPLUG");
        assertThat(alerts(tenant.adminToken()).get("items")).isEmpty();
        assertThat(body(perform(get("/api/v1/alerts/unread"), tenant.adminToken())).get("count").asInt()).isZero();
    }

    @Test
    void arrivalsAndDeparturesAreToldToWhomTheRulesSay() throws Exception {
        Sites s = sites("Alert sites");
        String viewer = newUserToken(s.fleet().tenant(), "VIEWER");
        rule(s.admin(), Map.of("kind", "SITE_ARRIVAL", "geofenceId", s.yard(), "audience", "EVERYONE"));
        rule(s.admin(), Map.of("kind", "SITE_DEPARTURE", "audience", "ADMINS"));
        // A rule about another vehicle matches nothing here.
        Fleet other = fleet(s.fleet().tenant());
        rule(s.admin(), Map.of("kind", "SITE_ARRIVAL", "vehicleId", other.vehicleId(), "audience", "EVERYONE"));

        drive(s.fleet());

        // The truck started at the depot (an arrival nobody asked about), left it, and arrived at the yard.
        assertThat(told(s.admin())).containsExactlyInAnyOrder("SITE_DEPARTURE Harare depot", "SITE_ARRIVAL Customer yard");
        assertThat(told(viewer)).as("departures are for administrators").containsExactly("SITE_ARRIVAL Customer yard");

        JsonNode arrival = null;
        JsonNode departure = null;
        for (JsonNode alert : alerts(s.admin()).get("items")) {
            if (alert.get("kind").asText().equals("SITE_ARRIVAL")) {
                arrival = alert;
            } else {
                departure = alert;
            }
        }
        assertThat(arrival.get("geofenceId").asLong()).isEqualTo(s.yard());
        assertThat(arrival.get("vehicleId").asLong()).isEqualTo(s.fleet().vehicleId());
        assertThat(arrival.get("data").get("vehicle").asText()).isEqualTo(s.fleet().regNo());
        assertThat(arrival.get("unread").asBoolean()).isTrue();
        assertThat(departure.get("geofenceId").asLong()).isEqualTo(s.depot());
        assertThat(departure.get("data").get("staySeconds").asLong()).as("one minute at the depot").isEqualTo(60);

        // Going through the same positions again tells nobody twice.
        processor.request(s.fleet().deviceId(), null, "test");
        assertThat(process(s.fleet().deviceId()).rewound()).isTrue();
        dispatch();
        assertThat(told(s.admin())).hasSize(2);
        assertThat(count("SELECT count(*) FROM notification WHERE tenant_id = ?", s.fleet().tenant().tenantId())).isEqualTo(2);
    }

    @Test
    void aPersonalRuleTellsOnlyItsMaker() throws Exception {
        Sites s = sites("Alert personal");
        String viewer = newUserToken(s.fleet().tenant(), "VIEWER");
        String dispatcherUser = newUserToken(s.fleet().tenant(), "DISPATCHER");

        // A viewer sets up alerts for themselves, not for others.
        assertThat(status(perform(post("/api/v1/alerts/rules"), viewer,
                Map.of("kind", "SITE_ARRIVAL", "geofenceId", s.depot(), "audience", "EVERYONE")))).isEqualTo(403);
        long mine = rule(viewer, Map.of("kind", "SITE_ARRIVAL", "geofenceId", s.depot(), "audience", "ME"));
        assertThat(body(perform(get("/api/v1/alerts/rules"), viewer)).findValuesAsText("audience")).contains("ME");

        // Nobody else sees it or changes it, the administrator included.
        assertThat(body(perform(get("/api/v1/alerts/rules"), s.admin())).findValuesAsText("audience")).doesNotContain("ME");
        assertThat(status(perform(delete("/api/v1/alerts/rules/" + mine), s.admin()))).isEqualTo(404);
        assertThat(status(perform(put("/api/v1/alerts/rules/" + mine), dispatcherUser, Map.of("enabled", false)))).isEqualTo(404);
        // A viewer does not change the shared ones.
        long shared = body(perform(get("/api/v1/alerts/rules"), s.admin())).get(0).get("id").asLong();
        assertThat(status(perform(put("/api/v1/alerts/rules/" + shared), viewer, Map.of("enabled", false)))).isEqualTo(403);
        assertThat(status(perform(delete("/api/v1/alerts/rules/" + shared), viewer))).isEqualTo(403);

        drive(s.fleet());
        assertThat(told(viewer)).containsExactly("SITE_ARRIVAL Harare depot");
        assertThat(told(s.admin())).isEmpty();
        assertThat(told(dispatcherUser)).isEmpty();

        // The viewer removes their own rule.
        assertThat(status(perform(delete("/api/v1/alerts/rules/" + mine), viewer))).isEqualTo(204);
        assertThat(body(perform(get("/api/v1/alerts/rules"), viewer)).findValuesAsText("audience")).doesNotContain("ME");
    }

    @Test
    void eachUserHasTheirOwnSeenMark() throws Exception {
        Sites s = sites("Alert seen");
        String viewer = newUserToken(s.fleet().tenant(), "VIEWER");
        rule(s.admin(), Map.of("kind", "SITE_ARRIVAL", "audience", "EVERYONE"));
        drive(s.fleet());

        JsonNode unread = body(perform(get("/api/v1/alerts/unread"), s.admin()));
        assertThat(unread.get("count").asInt()).as("arrived at the depot and at the yard").isEqualTo(2);
        long latest = unread.get("latestId").asLong();
        assertThat(alerts(s.admin()).get("unread").asInt()).isEqualTo(2);

        // The administrator reads them; the viewer has not.
        assertThat(body(perform(post("/api/v1/alerts/seen"), s.admin(), Map.of("upTo", latest))).get("count").asInt()).isZero();
        assertThat(alerts(s.admin()).get("items").findValues("unread")).allMatch(node -> !node.asBoolean());
        assertThat(body(perform(get("/api/v1/alerts/unread"), viewer)).get("count").asInt()).isEqualTo(2);

        // The mark never moves back, and never beyond what exists.
        perform(post("/api/v1/alerts/seen"), s.admin(), Map.of("upTo", 0));
        assertThat(body(perform(get("/api/v1/alerts/unread"), s.admin())).get("count").asInt()).isZero();
        perform(post("/api/v1/alerts/seen"), viewer, Map.of("upTo", Long.MAX_VALUE));
        assertThat(count("SELECT max(seen_up_to) FROM notification_seen WHERE tenant_id = ? AND seen_up_to > ?",
                s.fleet().tenant().tenantId(), 0L)).isEqualTo(latest);

        // Someone who joins later is not greeted with everything that happened before.
        String late = newUserToken(s.fleet().tenant(), "DISPATCHER");
        assertThat(body(perform(get("/api/v1/alerts/unread"), late)).get("count").asInt()).isZero();
        assertThat(alerts(late).get("items")).as("but can read it").hasSize(2);

        // Pages: one at a time, newest first.
        JsonNode first = body(perform(get("/api/v1/alerts?limit=1"), s.admin()));
        assertThat(first.get("items")).hasSize(1);
        assertThat(first.get("more").asBoolean()).isTrue();
        JsonNode second = body(perform(get("/api/v1/alerts?limit=1&before=" + first.get("items").get(0).get("id").asLong()), s.admin()));
        assertThat(second.get("items")).hasSize(1);
        assertThat(second.get("more").asBoolean()).isFalse();
    }

    @Test
    void anOverspeedIsToldOnceAndNeitherOldNewsNorThePastOfANewRule() throws Exception {
        TenantFixture tenant = newTenant("Alert overspeed");
        Fleet fleet = fleet(tenant, Map.of("speedLimitKmh", 100));
        String viewer = newUserToken(tenant, "VIEWER");
        ingest(scenario(Scenario.OVERSPEED, fleet.imei(), yesterday(8), 12));
        process(fleet.deviceId());
        long events = count("SELECT count(*) FROM event WHERE device_id = ? AND type = 'OVERSPEED'", fleet.deviceId());
        assertThat(events).isPositive();
        assertThat(count("SELECT count(*) FROM notify_queue WHERE device_id = ?", fleet.deviceId())).isPositive();

        // The client's rules were made today: yesterday's driving is not theirs to report.
        dispatch();
        assertThat(alerts(viewer).get("items")).isEmpty();
        assertThat(count("SELECT count(*) FROM notify_queue WHERE device_id = ?", fleet.deviceId())).isZero();

        // The same records with rules that were already there, but read by a dispatcher that calls anything over
        // an hour old "old news" (a tracker back from a day without coverage).
        systemDb.jdbc().sql("UPDATE notify_rule SET active_from = now() - interval '3 days' WHERE tenant_id = ?")
                .param(1, tenant.tenantId()).update();
        systemDb.jdbc().sql("DELETE FROM event WHERE device_id = ?").param(1, fleet.deviceId()).update();
        processor.request(fleet.deviceId(), null, "test");
        process(fleet.deviceId());
        NotificationDispatcher strict = new NotificationDispatcher(systemDb, json, new SimpleMeterRegistry(),
                new NotifyProperties(Duration.ofHours(1), null, null));
        while (strict.dispatch(500) == 500) {
            // until the queue is empty
        }
        assertThat(alerts(viewer).get("items")).isEmpty();

        // And with the ordinary dispatcher: told, to everyone, at most once per quiet period.
        systemDb.jdbc().sql("DELETE FROM event WHERE device_id = ?").param(1, fleet.deviceId()).update();
        processor.request(fleet.deviceId(), null, "test");
        process(fleet.deviceId());
        dispatch();
        JsonNode items = alerts(viewer).get("items");
        assertThat(items.size()).isBetween(1, (int) events);
        JsonNode alert = items.get(0);
        assertThat(alert.get("kind").asText()).isEqualTo("OVERSPEED");
        assertThat(alert.get("data").get("vehicle").asText()).isEqualTo(fleet.regNo());
        assertThat(alert.get("data").get("limitKmh").asDouble()).isEqualTo(100);
        assertThat(alert.get("data").get("speedKmh").asDouble()).isGreaterThan(100);

        // A replay queues nothing new and tells nobody again.
        processor.request(fleet.deviceId(), null, "test");
        process(fleet.deviceId());
        assertThat(count("SELECT count(*) FROM notify_queue WHERE device_id = ?", fleet.deviceId())).isZero();
        dispatch();
        assertThat(alerts(viewer).get("items")).hasSize(items.size());

        // Switched off, a rule tells nothing; switched on again it counts from that moment.
        JsonNode overspeed = null;
        for (JsonNode candidate : body(perform(get("/api/v1/alerts/rules"), tenant.adminToken()))) {
            if (candidate.get("kind").asText().equals("OVERSPEED")) {
                overspeed = candidate;
            }
        }
        long ruleId = overspeed.get("id").asLong();
        assertThat(body(perform(put("/api/v1/alerts/rules/" + ruleId), tenant.adminToken(), Map.of("enabled", false)))
                .get("enabled").asBoolean()).isFalse();
        JsonNode on = body(perform(put("/api/v1/alerts/rules/" + ruleId), tenant.adminToken(), Map.of("enabled", true)));
        assertThat(Instant.parse(on.get("activeFrom").asText())).isAfter(Instant.now().minus(1, ChronoUnit.MINUTES));
    }

    @Test
    void aSilentTrackerIsToldToAdministratorsAndDispatchers() throws Exception {
        Sites s = sites("Alert silent");
        String viewer = newUserToken(s.fleet().tenant(), "VIEWER");
        String dispatcherUser = newUserToken(s.fleet().tenant(), "DISPATCHER");
        drive(s.fleet());
        assertThat(told(s.admin())).isEmpty();

        body(perform(put("/api/v1/platform/devices/" + s.fleet().deviceId() + "/settings"), platformToken(),
                Map.of("ignitionSource", "AUTO", "offlineAfterS", 120)));
        // Silent since long before any age limit: still news, because it is noticed now.
        systemDb.jdbc().sql("UPDATE device SET last_received_at = now() - interval '5 days' WHERE id = ?")
                .param(1, s.fleet().deviceId()).update();
        assertThat(offline.run()).isPositive();
        dispatch();

        assertThat(told(s.admin())).containsExactly("TRACKER_SILENT");
        assertThat(told(dispatcherUser)).containsExactly("TRACKER_SILENT");
        assertThat(told(viewer)).isEmpty();
        assertThat(alerts(s.admin()).get("items").get(0).get("data").get("vehicle").asText()).isEqualTo(s.fleet().regNo());
    }

    @Test
    void theLiveStreamSaysWhenTheClientHasANewAlert() throws Exception {
        Sites a = sites("Alert stream A");
        rule(a.admin(), Map.of("kind", "SITE_ARRIVAL", "audience", "EVERYONE"));
        TenantFixture b = newTenant("Alert stream B");
        driveUnmatched(a.fleet());

        // The test context ends a stream after two seconds (ift.stream.max-duration) and looks every 200 ms.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> streamA = pool.submit(() -> perform(get(LiveStreamController.PATH), a.admin()).getResponse().getContentAsString());
            Future<String> streamB = pool.submit(() -> perform(get(LiveStreamController.PATH), b.adminToken()).getResponse().getContentAsString());
            Thread.sleep(600);
            dispatch();
            // It says only that there is something: the alert itself is read with the user's own rights.
            assertThat(streamA.get(20, TimeUnit.SECONDS)).contains("event: alerts").doesNotContain("Customer yard");
            assertThat(streamB.get(20, TimeUnit.SECONDS)).doesNotContain("event: alerts");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rulesAreChecked() throws Exception {
        Sites s = sites("Alert rules");
        String admin = s.admin();
        assertThat(status(perform(post("/api/v1/alerts/rules"), admin, Map.of("kind", "SUNRISE", "audience", "EVERYONE")))).isEqualTo(400);
        assertThat(status(perform(post("/api/v1/alerts/rules"), admin, Map.of("kind", "OVERSPEED", "audience", "NEIGHBOURS")))).isEqualTo(400);
        assertThat(status(perform(post("/api/v1/alerts/rules"), admin,
                Map.of("kind", "OVERSPEED", "geofenceId", s.depot(), "audience", "EVERYONE")))).as("a site on a speed alert").isEqualTo(400);
        assertThat(status(perform(post("/api/v1/alerts/rules"), admin,
                Map.of("kind", "SITE_ARRIVAL", "geofenceId", 987_654_321L, "audience", "EVERYONE")))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/alerts/rules"), admin,
                Map.of("kind", "OVERSPEED", "vehicleId", 987_654_321L, "audience", "EVERYONE")))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/alerts/rules"), admin, Map.of("kind", "OVERSPEED", "audience", "EVERYONE"))))
                .as("every client starts with this one").isEqualTo(409);

        long arrival = rule(admin, Map.of("kind", "SITE_ARRIVAL", "geofenceId", s.depot(), "audience", "DISPATCH"));
        JsonNode changed = body(perform(put("/api/v1/alerts/rules/" + arrival), admin, Map.of("audience", "ADMINS")));
        assertThat(changed.get("audience").asText()).isEqualTo("ADMINS");
        assertThat(changed.get("geofenceName").asText()).isEqualTo("Harare depot");
        assertThat(changed.get("siteRemoved").asBoolean()).isFalse();

        // A removed site leaves its rule behind, marked.
        assertThat(status(perform(delete("/api/v1/geofences/" + s.depot()), admin))).isEqualTo(204);
        JsonNode after = null;
        for (JsonNode candidate : body(perform(get("/api/v1/alerts/rules"), admin))) {
            if (candidate.get("id").asLong() == arrival) {
                after = candidate;
            }
        }
        assertThat(after.get("siteRemoved").asBoolean()).isTrue();
        assertThat(status(perform(delete("/api/v1/alerts/rules/" + arrival), admin))).isEqualTo(204);
        assertThat(status(perform(delete("/api/v1/alerts/rules/" + arrival), admin))).isEqualTo(404);

        // Staff belong to no client and have no alerts.
        assertThat(status(perform(get("/api/v1/alerts"), platformToken()))).isEqualTo(403);
    }

    @Test
    void aClientSeesOnlyItsOwnAlertsAndRules() throws Exception {
        Sites a = sites("Alert client A");
        long ruleOfA = rule(a.admin(), Map.of("kind", "SITE_ARRIVAL", "audience", "EVERYONE"));
        drive(a.fleet());
        assertThat(told(a.admin())).hasSize(2);

        TenantFixture b = newTenant("Alert client B");
        assertThat(alerts(b.adminToken()).get("items")).isEmpty();
        assertThat(body(perform(get("/api/v1/alerts/unread"), b.adminToken())).get("latestId").asLong()).isZero();
        JsonNode rulesOfB = body(perform(get("/api/v1/alerts/rules"), b.adminToken()));
        assertThat(rulesOfB).hasSize(3);
        assertThat(rulesOfB.findValues("id")).noneMatch(id -> id.asLong() == ruleOfA);
        assertThat(status(perform(put("/api/v1/alerts/rules/" + ruleOfA), b.adminToken(), Map.of("enabled", false)))).isEqualTo(404);
        assertThat(status(perform(delete("/api/v1/alerts/rules/" + ruleOfA), b.adminToken()))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/alerts/rules"), b.adminToken(),
                Map.of("kind", "SITE_ARRIVAL", "geofenceId", a.depot(), "audience", "EVERYONE")))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/alerts/rules"), b.adminToken(),
                Map.of("kind", "OVERSPEED", "vehicleId", a.fleet().vehicleId(), "audience", "ME")))).isEqualTo(404);
        // Marking as seen cannot reach into another client's alerts.
        long latestOfA = body(perform(get("/api/v1/alerts/unread"), a.admin())).get("latestId").asLong();
        assertThat(body(perform(post("/api/v1/alerts/seen"), b.adminToken(), Map.of("upTo", latestOfA))).get("count").asInt()).isZero();
        assertThat(body(perform(get("/api/v1/alerts/unread"), a.admin())).get("count").asInt()).isEqualTo(2);
    }

    private void event(Fleet fleet, String type, int minutesAgo, Integer endedMinutesAgo, String payload) {
        systemDb.jdbc().sql("""
                        INSERT INTO event (tenant_id, vehicle_id, device_id, type, start_time, end_time, lat, lon, payload,
                            generation)
                        VALUES (:t, :v, :d, :type, now() - make_interval(mins => :ago),
                            now() - make_interval(mins => CAST(:ended AS int)), -17.8, 31.05, CAST(:payload AS jsonb), 0)""")
                .param("t", fleet.tenant().tenantId()).param("v", fleet.vehicleId()).param("d", fleet.deviceId())
                .param("type", type).param("ago", minutesAgo).param("ended", endedMinutesAgo).param("payload", payload)
                .update();
    }

    /** The kinds no drive in these tests produces: the event is written as the processing engine would write it. */
    @Test
    void harshDrivingPowerAndDriverTagEventsBecomeTheirAlerts() throws Exception {
        Sites s = sites("Alert kinds");
        Fleet fleet = s.fleet();
        String viewer = newUserToken(fleet.tenant(), "VIEWER");
        rule(s.admin(), Map.of("kind", "HARSH_DRIVING", "audience", "EVERYONE"));
        rule(s.admin(), Map.of("kind", "DRIVER_TAG", "audience", "EVERYONE"));
        systemDb.jdbc().sql("UPDATE notify_rule SET active_from = now() - interval '2 hours' WHERE tenant_id = ?")
                .param(1, fleet.tenant().tenantId()).update();

        event(fleet, "HARSH_BRAKING", 40, null, "{\"speedKmh\": 62}");
        event(fleet, "HARSH_CORNERING", 39, null, "{\"speedKmh\": 48}"); // a minute later: the same bad moment
        event(fleet, "HARSH_ACCELERATION", 30, null, "{}");
        event(fleet, "POWER_UNPLUG", 20, null, "{}");
        event(fleet, "UNKNOWN_TAG", 10, null, "{\"tag\": \"A1B2C3D4\"}");
        event(fleet, "NO_DRIVER_TAG", 60, 2, "{}"); // a trip that began an hour ago and has just ended
        dispatch();

        List<String> admin = new java.util.ArrayList<>();
        JsonNode items = alerts(s.admin()).get("items");
        items.forEach(item -> admin.add(item.get("kind").asText() + ":" + item.get("data").get("eventType").asText()));
        assertThat(admin).containsExactly("DRIVER_TAG:NO_DRIVER_TAG", "DRIVER_TAG:UNKNOWN_TAG", "POWER_UNPLUG:POWER_UNPLUG",
                "HARSH_DRIVING:HARSH_ACCELERATION", "HARSH_DRIVING:HARSH_BRAKING");
        assertThat(items.get(0).get("data").get("tripStart").asText()).isNotBlank();
        assertThat(Instant.parse(items.get(0).get("occurredAt").asText()))
                .as("a trip with no tag is news when it ends").isAfter(Instant.now().minus(5, ChronoUnit.MINUTES));
        assertThat(items.get(1).get("data").get("tag").asText()).isEqualTo("A1B2C3D4");
        assertThat(items.get(4).get("data").get("speedKmh").asDouble()).isEqualTo(62.0);
        assertThat(items.get(4).get("data").get("vehicle").asText()).isEqualTo(fleet.regNo());

        // Power disconnected goes to administrators and dispatchers by default; the rest was set for everyone.
        assertThat(told(viewer)).containsExactly("DRIVER_TAG", "DRIVER_TAG", "HARSH_DRIVING", "HARSH_DRIVING");
    }
}
