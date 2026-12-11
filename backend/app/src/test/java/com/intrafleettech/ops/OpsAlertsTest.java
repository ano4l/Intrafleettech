package com.intrafleettech.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.ingest.TraccarForwardController;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The alerts from measurement to message (P6-4): real records in the real database, and a local listener standing
 * in for the alert channel. The exit gate of Phase 6 in small: a tracker that was reporting stops, and someone is
 * told once; it reports again, and they are told that too.
 */
class OpsAlertsTest extends IntegrationTest {

    /** One message as the channel received it. */
    private record Message(String title, String priority, String body) {
    }

    @Autowired
    private HealthChecks checks;

    private HttpServer channel;
    private final List<Message> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger refuseNext = new AtomicInteger();
    private AlertService alerts;

    @BeforeEach
    void startChannel() throws Exception {
        channel = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        channel.createContext("/alerts", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean refuse = refuseNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
            if (!refuse) {
                received.add(new Message(exchange.getRequestHeaders().getFirst("Title"),
                        exchange.getRequestHeaders().getFirst("Priority"), body));
            }
            exchange.sendResponseHeaders(refuse ? 503 : 200, -1);
            exchange.close();
        });
        channel.start();
        AlertProperties settings = new AlertProperties(true, "test", "http://127.0.0.1:" + channel.getAddress().getPort()
                + "/alerts", "ntfy", null, null, null, null, null, null, null, null, null, null, true, null, null, null, null);
        alerts = new AlertService(checks, new AlertNotifier(settings, json), settings, systemDb);

        // Other tests share this database: their trackers must not count as "just reported", and any alert left
        // by an earlier run is closed.
        systemDb.jdbc().sql("""
                UPDATE device SET last_received_at = now() - interval '3 hours'
                WHERE last_received_at > now() - interval '3 hours'""").update();
        systemDb.jdbc().sql("UPDATE ops_alert SET firing = false, notified_at = now()").update();
    }

    @AfterEach
    void stopChannel() {
        channel.stop(0);
    }

    private void forward(String imei, Instant time, boolean ignition) throws Exception {
        ObjectNode payload = json.createObjectNode();
        ObjectNode position = payload.putObject("position");
        position.put("id", 0);
        position.put("deviceTime", time.toString());
        position.put("serverTime", Instant.now().toString());
        position.put("valid", true);
        position.put("latitude", -17.8292);
        position.put("longitude", 31.0522);
        position.put("altitude", 1490.0);
        position.put("speed", ignition ? 27.0 : 0.0);
        position.put("course", 90.0);
        ObjectNode values = position.putObject("attributes");
        values.put("sat", 9);
        values.put("priority", 0);
        values.put("event", 0);
        values.put("ignition", ignition);
        values.put("motion", ignition);
        payload.putObject("device").put("uniqueId", imei);
        assertThat(status(mvc.perform(post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload))
                .header(TraccarForwardController.SECRET_HEADER, TestDatabase.INGEST_SECRET)).andReturn())).isEqualTo(200);
    }

    private long tracker(String imei) throws Exception {
        TenantFixture client = newTenant("Ops");
        String staff = platformToken();
        long vehicle = body(perform(post("/api/v1/vehicles"), client.adminToken(), Map.of("regNo", "OP" + unique()))).get("id").asLong();
        long device = body(perform(post("/api/v1/platform/devices"), staff, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), staff));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), staff, Map.of("tenantId", client.tenantId(),
                "vehicleId", vehicle, "effectiveFrom", Instant.now().minus(2, ChronoUnit.DAYS).toString())));
        return device;
    }

    private void lastHeardMinutesAgo(long device, int minutes) {
        systemDb.jdbc().sql("UPDATE device SET last_received_at = now() - make_interval(mins => :m) WHERE id = :d")
                .param("m", minutes).param("d", device).update();
    }

    private List<Message> about(String title) {
        return received.stream().filter(m -> m.title() != null && m.title().contains(title)).toList();
    }

    private static AlertService.Alert alert(AlertService.Status status, String key) {
        return status.alerts().stream().filter(a -> a.key().equals(key)).findFirst().orElse(null);
    }

    @Test
    void aTrackerThatStopsReportingRaisesOneAlertAndItsReturnEndsIt() throws Exception {
        String imei = newImei();
        long device = tracker(imei);
        forward(imei, Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.SECONDS), true);

        // Reporting with the ignition on: nothing to say.
        AlertService.Status status = alerts.evaluate();
        assertThat(status.health().expectedTrackers()).isEqualTo(1);
        assertThat(status.health().reportingTrackers()).isEqualTo(1);
        assertThat(status.health().secondsSinceRecord()).isLessThan(60);
        assertThat(about("No records")).isEmpty();

        // Four minutes of silence is still within the limit; six is not.
        lastHeardMinutesAgo(device, 4);
        alerts.evaluate();
        assertThat(about("No records")).isEmpty();

        lastHeardMinutesAgo(device, 6);
        status = alerts.evaluate();
        assertThat(alert(status, AlertRules.NO_RECORDS).firing()).isTrue();
        assertThat(about("No records")).hasSize(1);
        Message started = about("No records").get(0);
        assertThat(started.title()).isEqualTo("[test] Intrafleettech: No records are arriving");
        assertThat(started.priority()).isEqualTo("high");
        assertThat(started.body()).contains("6 minutes").contains("1 of ");

        // Still silent a minute later: the alert is not repeated.
        alerts.evaluate();
        alerts.evaluate();
        assertThat(about("No records")).hasSize(1);

        // Long after, the tracker no longer counts as expected, but nothing has arrived: the outage is not over.
        lastHeardMinutesAgo(device, 45);
        status = alerts.evaluate();
        assertThat(status.health().expectedTrackers()).isZero();
        assertThat(alert(status, AlertRules.NO_RECORDS).firing()).isTrue();
        assertThat(about("No records")).hasSize(1);

        // A record arrives.
        forward(imei, Instant.now().truncatedTo(ChronoUnit.SECONDS), true);
        status = alerts.evaluate();
        assertThat(alert(status, AlertRules.NO_RECORDS).firing()).isFalse();
        assertThat(about("No records")).hasSize(2);
        Message ended = about("No records").get(1);
        assertThat(ended.title()).isEqualTo("[test] Intrafleettech resolved: No records are arriving");
        assertThat(ended.priority()).isEqualTo("default");
    }

    @Test
    void aParkedFleetIsNotAnOutage() throws Exception {
        String imei = newImei();
        long device = tracker(imei);
        forward(imei, Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.SECONDS), false);
        lastHeardMinutesAgo(device, 20);

        AlertService.Status status = alerts.evaluate();
        assertThat(status.health().expectedTrackers()).isZero();
        assertThat(about("No records")).isEmpty();
    }

    @Test
    void anAlertTheChannelRefusedIsSentAgain() throws Exception {
        String imei = newImei();
        long device = tracker(imei);
        forward(imei, Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.SECONDS), true);
        alerts.evaluate(); // the backup alert of this test's settings goes out here, with the channel working
        lastHeardMinutesAgo(device, 6);

        refuseNext.set(1);
        AlertService.Status status = alerts.evaluate();
        assertThat(alert(status, AlertRules.NO_RECORDS).firing()).isTrue();
        assertThat(alert(status, AlertRules.NO_RECORDS).notifiedAt()).isNull();
        assertThat(about("No records")).isEmpty();

        status = alerts.evaluate();
        assertThat(about("No records")).hasSize(1);
        assertThat(alert(status, AlertRules.NO_RECORDS).notifiedAt()).isNotNull();
    }

    /** The backup job connects as the database superuser and records each run; so does this test. */
    private static void backupRan(boolean ok, String detail) throws Exception {
        try (Connection connection = DriverManager.getConnection(TestDatabase.url("ift"),
                TestDatabase.POSTGRES.getUsername(), TestDatabase.POSTGRES.getPassword());
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO backup_run (started_at, ok, bytes, detail) VALUES (now() - interval '1 minute', ?, ?, ?)")) {
            insert.setBoolean(1, ok);
            insert.setObject(2, ok ? 123_456L : null);
            insert.setString(3, detail);
            insert.executeUpdate();
        }
    }

    @Test
    void theBackupAlertFollowsWhatTheBackupJobRecorded() throws Exception {
        try (Connection connection = DriverManager.getConnection(TestDatabase.url("ift"),
                TestDatabase.POSTGRES.getUsername(), TestDatabase.POSTGRES.getPassword())) {
            connection.createStatement().executeUpdate("DELETE FROM backup_run");
        }
        AlertService.Status status = alerts.evaluate();
        assertThat(alert(status, AlertRules.BACKUP).firing()).isTrue();
        assertThat(alert(status, AlertRules.BACKUP).detail()).isEqualTo("No backup has run yet.");
        assertThat(about("backup is not working")).hasSize(1);

        backupRan(true, "ift 100 kB, traccar 20 kB");
        status = alerts.evaluate();
        assertThat(alert(status, AlertRules.BACKUP).firing()).isFalse();
        assertThat(status.health().backup().bytes()).isEqualTo(123_456L);
        assertThat(about("backup is not working")).hasSize(2);

        backupRan(false, "upload refused");
        status = alerts.evaluate();
        assertThat(alert(status, AlertRules.BACKUP).firing()).isTrue();
        assertThat(alert(status, AlertRules.BACKUP).detail()).contains("upload refused");
        assertThat(about("backup is not working")).hasSize(3);
    }

    @Test
    void staffSeeTheStatusAndClientsDoNot() throws Exception {
        tracker(newImei());
        TenantFixture client = newTenant("Outside");
        assertThat(status(perform(get("/api/v1/platform/ops/status"), client.adminToken()))).isEqualTo(403);
        assertThat(status(perform(post("/api/v1/platform/ops/test-alert"), client.adminToken()))).isEqualTo(403);

        JsonNode status = body(perform(get("/api/v1/platform/ops/status"), platformToken()));
        assertThat(status.get("environment").asText()).isEqualTo("development");
        assertThat(status.get("channelConfigured").asBoolean()).isFalse();
        assertThat(status.get("health").get("activeTrackers").asInt()).isPositive();
        assertThat(status.get("health").has("diskUsedPercent")).isTrue();
        assertThat(status.get("alerts").isArray()).isTrue();

        // With no channel configured the test message is only logged, and the answer says so.
        JsonNode test = body(perform(post("/api/v1/platform/ops/test-alert"), platformToken()));
        assertThat(test.get("channelConfigured").asBoolean()).isFalse();
        assertThat(test.get("delivered").asBoolean()).isFalse();
    }
}
