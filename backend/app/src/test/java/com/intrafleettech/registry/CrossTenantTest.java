package com.intrafleettech.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Cross-tenant suite (progress.md P1-5): client B must not read, change or even detect client A's data through any
 * endpoint. Every endpoint is listed below; a new endpoint fails {@link #everyEndpointIsReviewed} until it is added
 * to the list and covered here.
 */
class CrossTenantTest extends IntegrationTest {

    /** Every endpoint, reviewed for tenant isolation. Add new endpoints here only together with a test below. */
    private static final Set<String> REVIEWED = Set.of(
            "POST /api/v1/auth/login", "POST /api/v1/auth/refresh", "POST /api/v1/auth/logout", "GET /api/v1/me",
            "POST /api/v1/me/password", // only the caller, by the subject of the token
            "GET /api/v1/vehicles", "POST /api/v1/vehicles", "GET /api/v1/vehicles/{id}", "PUT /api/v1/vehicles/{id}",
            "DELETE /api/v1/vehicles/{id}",
            "GET /api/v1/drivers", "POST /api/v1/drivers", "GET /api/v1/drivers/{id}", "PUT /api/v1/drivers/{id}",
            "DELETE /api/v1/drivers/{id}",
            "GET /api/v1/tags", "POST /api/v1/tags", "GET /api/v1/tags/{id}", "PUT /api/v1/tags/{id}/driver",
            "GET /api/v1/users", "POST /api/v1/users", "GET /api/v1/users/{id}", "PUT /api/v1/users/{id}",
            "GET /api/v1/devices", "GET /api/v1/devices/{id}",
            "GET /api/v1/vehicles/{vehicleId}/trips", "GET /api/v1/vehicles/{vehicleId}/telemetry",
            "GET /api/v1/events", "GET /api/v1/events/{id}", "POST /api/v1/events/{id}/acknowledge",
            "GET /api/v1/fleet/summary", "GET /api/v1/fleet/vehicles", "GET /api/v1/fleet/vehicles/{id}",
            "GET /api/v1/vehicles/{vehicleId}/positions", "GET /api/v1/trips", "GET /api/v1/trips/{id}",
            "GET /api/v1/stream/positions", // FleetApiTest.theLiveStreamCarriesOnlyTheClientsOwnVehicles
            "GET /api/v1/platform/tenants/{id}/users", "GET /api/v1/platform/tenants/{id}/vehicles",
            "POST /api/v1/platform/tenants/{id}/vehicles", "GET /api/v1/platform/devices/{id}/diagnostics",
            "GET /api/v1/platform/tenants", "POST /api/v1/platform/tenants", "GET /api/v1/platform/tenants/{id}",
            "PUT /api/v1/platform/tenants/{id}", "POST /api/v1/platform/tenants/{id}/users",
            "GET /api/v1/platform/tenants/{id}/settings", "PUT /api/v1/platform/tenants/{id}/settings",
            "PUT /api/v1/platform/devices/{id}/settings", "POST /api/v1/platform/devices/{id}/reprocess",
            "GET /api/v1/platform/devices", "POST /api/v1/platform/devices", "GET /api/v1/platform/devices/{id}",
            "GET /api/v1/platform/devices/{id}/assignments", "POST /api/v1/platform/devices/{id}/assign",
            "POST /api/v1/platform/devices/{id}/activate", "POST /api/v1/platform/devices/{id}/retire",
            "POST /api/v1/platform/devices/{id}/reinstate",
            // CommandsTest.onlyStaffSendCommandsAndOnlyTheAllowedOnes
            "GET /api/v1/platform/devices/{deviceId}/commands", "POST /api/v1/platform/devices/{deviceId}/commands",
            "DELETE /api/v1/platform/devices/{deviceId}/commands/{commandId}",
            // BenchReportTest.theReportCountsWhatTheTrackerSent
            "GET /api/v1/platform/devices/{id}/bench-report", "GET /api/v1/platform/devices/{id}/records",
            "GET /api/v1/platform/ops/status", "POST /api/v1/platform/ops/test-alert", // staff only; counts, no client data
            // Sites and visits: GeofenceTest.aClientSeesAndChangesOnlyItsOwnSites
            "GET /api/v1/geofences", "POST /api/v1/geofences", "PUT /api/v1/geofences/{id}", "DELETE /api/v1/geofences/{id}",
            "GET /api/v1/geofences/visits",
            // Reports: ReportsTest.aClientsReportHoldsOnlyItsOwnFleet; AI summaries are built from that same report
            "GET /api/v1/reports/overview", "GET /api/v1/reports/export", "GET /api/v1/reports/pdf",
            "GET /api/v1/reports/insights/status",
            "POST /api/v1/reports/insights",
            "GET /api/v1/platform/tenants/{id}/reporting", "PUT /api/v1/platform/tenants/{id}/reporting", // staff only
            // Alerts and alert rules: NotificationsTest.aClientSeesOnlyItsOwnAlertsAndRules
            "GET /api/v1/alerts", "GET /api/v1/alerts/unread", "POST /api/v1/alerts/seen", "GET /api/v1/alerts/rules",
            "POST /api/v1/alerts/rules", "PUT /api/v1/alerts/rules/{id}", "DELETE /api/v1/alerts/rules/{id}",
            "POST /internal/ingest/traccar/positions"
    );

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    @Test
    void everyEndpointIsReviewed() {
        Set<String> actual = new TreeSet<>();
        for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith("/api/") && !pattern.startsWith("/internal/")) {
                    continue;
                }
                info.getMethodsCondition().getMethods().forEach(m -> actual.add(m.name() + " " + pattern));
                if (info.getMethodsCondition().getMethods().isEmpty()) {
                    actual.add("ANY " + pattern);
                }
            }
        }
        assertThat(actual).as("endpoints not in the cross-tenant review list").isSubsetOf(REVIEWED);
        assertThat(REVIEWED).as("reviewed endpoints that no longer exist").isSubsetOf(actual);
    }

    @Test
    void anotherClientCannotSeeOrChangeAnything() throws Exception {
        TenantFixture a = newTenant("Alpha");
        TenantFixture b = newTenant("Bravo");

        long vehicle = body(perform(post("/api/v1/vehicles"), a.adminToken(), Map.of("regNo", "AAA" + unique()))).get("id").asLong();
        long driver = body(perform(post("/api/v1/drivers"), a.adminToken(), Map.of("name", "Driver A"))).get("id").asLong();
        long tag = body(perform(post("/api/v1/tags"), a.adminToken(),
                Map.of("tagId", String.format("%016X", unique()), "driverId", driver))).get("id").asLong();
        long user = body(perform(post("/api/v1/users"), a.adminToken(), Map.of(
                "email", "a" + unique() + "@alpha.test", "displayName", "A", "password", "alpha-password-1", "role", "VIEWER")))
                .get("id").asLong();
        long device = newAssignedDevice(a.tenantId(), vehicle);
        // What processing derives for A (Phase 3): a trip and an event.
        systemDb.jdbc().sql("""
                        INSERT INTO trip (tenant_id, vehicle_id, device_id, start_time, end_time, distance_m, distance_source,
                                          max_speed_kmh, idle_s, status, generation)
                        VALUES (:t, :v, :d, now() - interval '2 hours', now() - interval '1 hour', 40000, 'GPS', 80, 0, 'CLOSED', 1)""")
                .param("t", a.tenantId()).param("v", vehicle).param("d", device).update();
        long event = systemDb.jdbc().sql("""
                        INSERT INTO event (tenant_id, vehicle_id, device_id, type, start_time, generation)
                        VALUES (:t, :v, :d, 'HARSH_BRAKING', now() - interval '90 minutes', 1) RETURNING id""")
                .param("t", a.tenantId()).param("v", vehicle).param("d", device).query(Long.class).single();
        assertThat(body(perform(get("/api/v1/vehicles/" + vehicle + "/trips"), a.adminToken()))).hasSize(1);
        assertThat(body(perform(get("/api/v1/events"), a.adminToken()))).hasSize(1);
        // The read side of the screens (Phase 4): a position, the fleet as it is now, trips across the client.
        systemDb.jdbc().sql("""
                        INSERT INTO position (tenant_id, device_id, vehicle_id, device_time, server_time, lat, lon, speed_kmh,
                                              fix_valid, source)
                        VALUES (:t, :d, :v, now() - interval '90 minutes', now(), -17.8, 31.0, 60, true, 'OWN_GATEWAY')""")
                .param("t", a.tenantId()).param("d", device).param("v", vehicle).update();
        long trip = body(perform(get("/api/v1/trips"), a.adminToken())).get(0).get("id").asLong();
        assertThat(body(perform(get("/api/v1/trips/" + trip), a.adminToken())).get("path").get("points")).hasSize(1);
        assertThat(body(perform(get("/api/v1/vehicles/" + vehicle + "/positions"), a.adminToken())).get("points")).hasSize(1);
        assertThat(body(perform(get("/api/v1/fleet/vehicles"), a.adminToken()))).hasSize(1);
        assertThat(body(perform(get("/api/v1/fleet/summary"), a.adminToken())).get("vehicles").asInt()).isEqualTo(1);

        String bt = b.adminToken();
        // Reads: not found, never forbidden (which would confirm the id exists).
        for (String path : new String[]{"/api/v1/vehicles/" + vehicle, "/api/v1/drivers/" + driver, "/api/v1/tags/" + tag,
                "/api/v1/users/" + user, "/api/v1/devices/" + device, "/api/v1/vehicles/" + vehicle + "/trips",
                "/api/v1/vehicles/" + vehicle + "/telemetry", "/api/v1/events/" + event,
                "/api/v1/fleet/vehicles/" + vehicle, "/api/v1/vehicles/" + vehicle + "/positions", "/api/v1/trips/" + trip}) {
            assertThat(status(perform(get(path), bt))).as("GET " + path).isEqualTo(404);
        }
        // Lists.
        assertThat(body(perform(get("/api/v1/vehicles"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/drivers"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/tags"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/devices"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/users"), bt))).hasSize(1); // only B's own admin
        assertThat(body(perform(get("/api/v1/events"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/events?vehicleId=" + vehicle), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/fleet/vehicles"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/trips"), bt))).isEmpty();
        assertThat(body(perform(get("/api/v1/trips?vehicleId=" + vehicle), bt))).isEmpty();
        JsonNode summary = body(perform(get("/api/v1/fleet/summary"), bt));
        assertThat(summary.get("vehicles").asInt()).isZero();
        assertThat(summary.get("tripsToday").asInt() + summary.get("unacknowledgedEvents").asInt()).isZero();
        // Writes.
        assertThat(status(perform(put("/api/v1/vehicles/" + vehicle), bt, Map.of("regNo", "HIJACK")))).isEqualTo(404);
        assertThat(status(perform(delete("/api/v1/vehicles/" + vehicle), bt))).isEqualTo(404);
        assertThat(status(perform(put("/api/v1/drivers/" + driver), bt, Map.of("name", "Hijack")))).isEqualTo(404);
        assertThat(status(perform(delete("/api/v1/drivers/" + driver), bt))).isEqualTo(404);
        assertThat(status(perform(put("/api/v1/tags/" + tag + "/driver"), bt, Map.of()))).isEqualTo(404);
        assertThat(status(perform(put("/api/v1/users/" + user), bt,
                Map.of("displayName", "x", "role", "TENANT_ADMIN", "status", "ACTIVE")))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/events/" + event + "/acknowledge"), bt))).isEqualTo(404);
        assertThat(body(perform(get("/api/v1/events/" + event), a.adminToken())).get("acknowledgedAt").isNull()).isTrue();
        // References to A's rows from B's own rows.
        assertThat(status(perform(post("/api/v1/tags"), bt,
                Map.of("tagId", String.format("%016X", unique()), "driverId", driver)))).isEqualTo(404);
        long bTag = body(perform(post("/api/v1/tags"), bt, Map.of("tagId", String.format("%016X", unique())))).get("id").asLong();
        assertThat(status(perform(put("/api/v1/tags/" + bTag + "/driver"), bt, Map.of("driverId", driver)))).isEqualTo(404);
        // Same registration number in two clients is fine: uniqueness is per client.
        String reg = body(perform(get("/api/v1/vehicles/" + vehicle), a.adminToken())).get("regNo").asText();
        assertThat(status(perform(post("/api/v1/vehicles"), bt, Map.of("regNo", reg)))).isEqualTo(201);

        // A's data is unchanged.
        assertThat(body(perform(get("/api/v1/vehicles/" + vehicle), a.adminToken())).get("regNo").asText()).isEqualTo(reg);
        assertThat(body(perform(get("/api/v1/tags/" + tag), a.adminToken())).get("driverId").asLong()).isEqualTo(driver);
    }

    @Test
    void clientUsersCannotUsePlatformEndpointsOrExceedTheirRole() throws Exception {
        TenantFixture a = newTenant("Alpha");
        String viewer = newUserToken(a, "VIEWER");
        String dispatcher = newUserToken(a, "DISPATCHER");
        for (String token : new String[]{a.adminToken(), viewer, dispatcher}) {
            assertThat(status(perform(get("/api/v1/platform/tenants"), token))).isEqualTo(403);
            assertThat(status(perform(get("/api/v1/platform/devices"), token))).isEqualTo(403);
            assertThat(status(perform(post("/api/v1/platform/tenants"), token, Map.of("name", "x")))).isEqualTo(403);
            // A client cannot read or change its own processing settings, nor ask for its history to be derived again.
            assertThat(status(perform(get("/api/v1/platform/tenants/" + a.tenantId() + "/settings"), token))).isEqualTo(403);
            assertThat(status(perform(put("/api/v1/platform/tenants/" + a.tenantId() + "/settings"), token,
                    Map.of("tripMinDistanceM", 1)))).isEqualTo(403);
            assertThat(status(perform(put("/api/v1/platform/devices/1/settings"), token, Map.of("ignitionSource", "MOVEMENT")))).isEqualTo(403);
            assertThat(status(perform(post("/api/v1/platform/devices/1/reprocess"), token))).isEqualTo(403);
            // Nor the staff views of its own users and vehicles, or a tracker's diagnostics.
            assertThat(status(perform(get("/api/v1/platform/tenants/" + a.tenantId() + "/users"), token))).isEqualTo(403);
            assertThat(status(perform(get("/api/v1/platform/tenants/" + a.tenantId() + "/vehicles"), token))).isEqualTo(403);
            assertThat(status(perform(post("/api/v1/platform/tenants/" + a.tenantId() + "/vehicles"), token,
                    Map.of("regNo", "X" + unique())))).isEqualTo(403);
            assertThat(status(perform(get("/api/v1/platform/devices/1/diagnostics"), token))).isEqualTo(403);
        }
        assertThat(status(perform(get("/api/v1/events"), viewer))).isEqualTo(200);
        assertThat(status(perform(post("/api/v1/events/0/acknowledge"), viewer))).isEqualTo(403);
        assertThat(status(perform(post("/api/v1/events/0/acknowledge"), dispatcher))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/vehicles"), viewer, Map.of("regNo", "V" + unique())))).isEqualTo(403);
        assertThat(status(perform(get("/api/v1/vehicles"), viewer))).isEqualTo(200);
        assertThat(status(perform(post("/api/v1/vehicles"), dispatcher, Map.of("regNo", "D" + unique())))).isEqualTo(201);
        assertThat(status(perform(get("/api/v1/users"), dispatcher))).isEqualTo(403);
        assertThat(status(perform(post("/api/v1/users"), dispatcher, Map.of(
                "email", "x" + unique() + "@a.test", "displayName", "x", "password", "dispatcher-made-1", "role", "TENANT_ADMIN"))))
                .isEqualTo(403);
    }

    @Test
    void platformStaffHaveNoTenantAndSeeNoClientRows() throws Exception {
        TenantFixture a = newTenant("Alpha");
        body(perform(post("/api/v1/vehicles"), a.adminToken(), Map.of("regNo", "P" + unique())));
        // Client endpoints need a tenant; platform staff have none, so they see nothing rather than everything.
        assertThat(status(perform(get("/api/v1/vehicles"), platformToken()))).isEqualTo(403);
        assertThat(status(perform(get("/api/v1/events"), platformToken()))).isEqualTo(403);
        for (String path : new String[]{"/api/v1/fleet/summary", "/api/v1/fleet/vehicles", "/api/v1/trips", "/api/v1/vehicles/1/positions"}) {
            assertThat(status(perform(get(path), platformToken()))).as("GET " + path).isEqualTo(403);
        }
    }

    private long newAssignedDevice(long tenantId, long vehicleId) throws Exception {
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform,
                Map.of("imei", newImei(), "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform,
                Map.of("tenantId", tenantId, "vehicleId", vehicleId)));
        return device;
    }
}
