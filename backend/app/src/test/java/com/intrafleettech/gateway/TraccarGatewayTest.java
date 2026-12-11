package com.intrafleettech.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.ingest.GoldenExpectations;
import com.intrafleettech.ingest.ReconciliationTailer;
import com.intrafleettech.ingest.TraccarForwardController;
import com.intrafleettech.simulator.GoldenRecord;
import com.intrafleettech.simulator.SimulatedTracker;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.simulator.Route;
import com.intrafleettech.simulator.Scenario;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.simulator.TrackerModel;
import com.intrafleettech.support.ApiTestSupport;
import com.intrafleettech.support.SwitchableProxy;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The real gateway (P2-3, P2-4, P2-7): a Traccar 6.18.1 container configured from deploy/traccar/traccar.xml,
 * a simulated tracker speaking Teltonika over TCP, and the application receiving Traccar's forwards over HTTP.
 * Saves the forwarded JSON for the golden record to target/golden/ for review.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "ift.ingest.tailer.enabled=true",
        "ift.ingest.tailer.initial-delay=PT1H",
        "ift.ingest.tailer.interval=PT1H",
        "ift.ingest.tailer.lag=0s",
        "ift.gateway.sync-enabled=false",
        "ift.alerts.enabled=false", "ift.reports.rollup-enabled=false", "ift.notify.enabled=false",
        // Spring keeps this context alive while later test classes run against the same database; a scheduler
        // here would process their trackers behind their backs. The soak runs its own processing loop instead.
        "ift.processing.enabled=false",
        "ift.commands.dispatch-enabled=false",
        "ift.auth.login-attempts-per-minute=100000",
        "ift.traccar.api-email=gateway@test.invalid",
        "ift.traccar.api-password=gateway-test-password"
})
@AutoConfigureMockMvc
class TraccarGatewayTest extends ApiTestSupport {

    private static final int APP_PORT = freePort();
    /** Traccar forwards here; the proxy passes it on to APP_PORT unless a test takes the app "down". */
    private static final int PROXY_PORT = freePort();
    private static final SwitchableProxy APP = new SwitchableProxy(PROXY_PORT, APP_PORT).up();
    /** Fixed host ports, so that restarting the Traccar container keeps them. */
    private static final int TRACCAR_API_PORT = freePort();
    private static final int TRACCAR_TCP_PORT = freePort();

    @SuppressWarnings("resource")
    private static final GenericContainer<?> TRACCAR = new GenericContainer<>(
            DockerImageName.parse(System.getProperty("ift.image.traccar", "traccar/traccar:6.18.1-debian")))
            .withNetwork(TestDatabase.NETWORK)
            .withEnv("DATABASE_PASSWORD", TestDatabase.TRACCAR_PASSWORD)
            .withEnv("FORWARD_URL", "http://host.testcontainers.internal:" + PROXY_PORT + TraccarForwardController.PATH)
            .withEnv("FORWARD_HEADER", TraccarForwardController.SECRET_HEADER + ": " + TestDatabase.INGEST_SECRET)
            .withCopyFileToContainer(MountableFile.forHostPath(TestDatabase.deployFile("traccar/traccar.xml")),
                    "/opt/traccar/conf/traccar.xml")
            .withExposedPorts(8082, 5027)
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPortBindings(
                    new PortBinding(Ports.Binding.bindPort(TRACCAR_API_PORT), new ExposedPort(8082)),
                    new PortBinding(Ports.Binding.bindPort(TRACCAR_TCP_PORT), new ExposedPort(5027))))
            .waitingFor(Wait.forHttp("/api/server").forPort(8082).withStartupTimeout(Duration.ofMinutes(4)));

    @DynamicPropertySource
    static void traccar(DynamicPropertyRegistry registry) {
        TestDatabase.start();
        Testcontainers.exposeHostPorts(APP_PORT, PROXY_PORT);
        if (!TRACCAR.isRunning()) {
            TRACCAR.start();
        }
        registry.add("server.port", () -> APP_PORT);
        registry.add("ift.traccar.api-url", () -> "http://" + TRACCAR.getHost() + ":" + TRACCAR_API_PORT);
    }

    @Autowired
    private ReconciliationTailer tailer;
    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;
    @Autowired
    private com.intrafleettech.config.DataSourceConfig.TraccarDb traccarDb;

    private String newRegisteredTracker() throws Exception {
        TenantFixture tenant = newTenant("Gateway");
        long vehicle = body(perform(post("/api/v1/vehicles"), tenant.adminToken(), Map.of("regNo", "GW" + unique()))).get("id").asLong();
        String imei = newImei();
        String platform = platformToken();
        long device = body(perform(post("/api/v1/platform/devices"), platform, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        JsonNode activated = body(perform(post("/api/v1/platform/devices/" + device + "/activate"), platform));
        assertThat(activated.get("traccarDeviceId").asLong()).isPositive();
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), platform, Map.of(
                "tenantId", tenant.tenantId(), "vehicleId", vehicle,
                "effectiveFrom", Instant.now().minus(1, ChronoUnit.DAYS).toString())));
        return imei;
    }

    private SimulatedTracker connect(String imei) throws IOException {
        return SimulatedTracker.connect(TRACCAR.getHost(), TRACCAR_TCP_PORT, imei, Duration.ofSeconds(15));
    }

    private long count(String sql, String imei) {
        return systemDb.jdbc().sql(sql).param("imei", imei).query(Long.class).single();
    }

    private static final String POSITIONS = "SELECT count(*) FROM position p JOIN device d ON d.id = p.device_id WHERE d.imei = :imei";
    private static final String RAW = "SELECT count(*) FROM ingest_raw WHERE imei = :imei";

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(250);
        }
    }

    @Autowired
    private com.intrafleettech.commands.CommandService commandService;

    /**
     * P5-5 against the real gateway: a command waits while the tracker is away (and Traccar does not keep it), goes
     * down the tracker's connection as plain text once it is connected, and the tracker's reply comes back through
     * ingest and is stored against the command, not as a position.
     */
    @Test
    void aCommandGoesDownTheTrackersConnectionAndItsReplyComesBack() throws Exception {
        String imei = newRegisteredTracker();
        String staff = platformToken();
        long device = systemDb.jdbc().sql("SELECT id FROM device WHERE imei = :imei").param("imei", imei).query(Long.class).single();
        String path = "/api/v1/platform/devices/" + device + "/commands";
        String answered = "SELECT count(*) FROM command_log c JOIN device d ON d.id = c.device_id WHERE d.imei = :imei AND c.status = 'ANSWERED'";

        JsonNode waiting = body(perform(post(path), staff, Map.of("command", "GetVer")));
        assertThat(waiting.get("status").asText()).isEqualTo("QUEUED");
        assertThat(waiting.get("note").asText()).contains("not connected");

        try (SimulatedTracker tracker = connect(imei)) {
            assertThat(tracker.send(List.of(GoldenRecord.allPilotReadings(Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS))))).isEqualTo(1);
            await("the position", () -> count(POSITIONS, imei) == 1);
            // Traccar did not keep the command itself: connecting brings nothing until we send it.
            assertThat(tracker.pollCommands(Duration.ofSeconds(2))).isZero();
            assertThat(body(perform(get(path), staff)).get("connection").asText()).isEqualTo("online");

            commandService.dispatchDue();
            assertThat(tracker.pollCommands(Duration.ofSeconds(5))).isEqualTo(1);
            // Exactly the text, with nothing added: this is what a real tracker has to parse.
            assertThat(tracker.receivedCommands()).containsExactly("getver");
            await("the reply to the first command", () -> count(answered, imei) == 1);

            // Connected: the next one goes out at once.
            JsonNode second = body(perform(post(path), staff, Map.of("command", "getparam 2004;2005")));
            assertThat(second.get("status").asText()).isEqualTo("SENT");
            assertThat(tracker.pollCommands(Duration.ofSeconds(5))).isEqualTo(1);
            assertThat(tracker.receivedCommands()).containsExactly("getver", "getparam 2004;2005");
            await("the reply to the second command", () -> count(answered, imei) == 2);
        }
        JsonNode list = body(perform(get(path), staff)).get("commands");
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("response").asText()).isEqualTo("SIM getparam 2004;2005");
        assertThat(list.get(1).get("response").asText()).isEqualTo("SIM getver");
        // The replies are not positions.
        assertThat(count(POSITIONS, imei)).isEqualTo(1);

        // Traccar keeps each reply in its own position table, where the tailer reads it again. The time stored with
        // the answer must be exactly Traccar's, or that second reading could be taken for another command's answer.
        List<java.sql.Timestamp> traccarTimes = traccarDb.jdbc().sql("""
                        SELECT p.servertime FROM tc_positions p JOIN tc_devices d ON d.id = p.deviceid
                        WHERE d.uniqueid = :imei AND p.attributes LIKE '%"result"%' ORDER BY p.id""")
                .param("imei", imei).query(java.sql.Timestamp.class).list();
        assertThat(traccarTimes).hasSize(2);
        List<java.time.OffsetDateTime> ours = systemDb.jdbc().sql("SELECT responded_at FROM command_log WHERE device_id = :d ORDER BY id")
                .param("d", device).query(java.time.OffsetDateTime.class).list();
        for (int i = 0; i < 2; i++) {
            assertThat(ours.get(i).toLocalDateTime()).isEqualTo(traccarTimes.get(i).toLocalDateTime());
        }
        // An older command that never got its reply: the tailer's second reading of the replies must not answer it.
        long silent = systemDb.jdbc().sql("""
                        INSERT INTO command_log (tenant_id, device_id, command, status, expires_at, sent_at)
                        SELECT tenant_id, id, 'getinfo', 'NO_REPLY', now() + interval '1 hour', now() - interval '1 minute'
                        FROM device WHERE id = :d RETURNING id""")
                .param("d", device).query(Long.class).single();
        tailer.runOnce();
        assertThat(systemDb.jdbc().sql("SELECT status FROM command_log WHERE id = :id").param("id", silent).query(String.class).single())
                .isEqualTo("NO_REPLY");
        assertThat(count(answered, imei)).isEqualTo(2);
        assertThat(count(POSITIONS, imei)).isEqualTo(1);

        // The tracker has gone again: the next command waits.
        await("Traccar to notice the tracker has gone", () -> {
            try {
                return "offline".equals(body(perform(get(path), staff)).get("connection").asText());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(body(perform(post(path), staff, Map.of("command", "getinfo"))).get("status").asText()).isEqualTo("QUEUED");
    }

    @Test
    void goldenRecordThroughTraccar() throws Exception {
        String imei = newRegisteredTracker();
        Instant time = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
        try (SimulatedTracker tracker = connect(imei)) {
            assertThat(tracker.accepted()).isTrue();
            assertThat(tracker.send(List.of(GoldenRecord.allPilotReadings(time)))).isEqualTo(1);
        }
        await("the golden position", () -> count(POSITIONS, imei) == 1);

        String forwarded = systemDb.jdbc().sql("SELECT payload::text FROM ingest_raw WHERE imei = :imei LIMIT 1")
                .param("imei", imei).query(String.class).single();
        Path golden = Path.of("target", "golden", "traccar-6.18.1-forward-golden.json");
        Files.createDirectories(golden.getParent());
        Files.writeString(golden, json.writerWithDefaultPrettyPrinter().writeValueAsString(json.readTree(forwarded)));

        var row = systemDb.jdbc().sql("""
                        SELECT p.lat, p.lon, p.altitude_m, p.speed_kmh, p.course, p.satellites, p.fix_valid, p.event_io_id,
                               p.device_time, p.readings::text AS readings
                        FROM position p JOIN device d ON d.id = p.device_id WHERE d.imei = :imei""")
                .param("imei", imei).query().singleRow();
        assertThat(((Number) row.get("lat")).doubleValue()).isEqualTo(GoldenExpectations.LAT);
        assertThat(((Number) row.get("lon")).doubleValue()).isEqualTo(GoldenExpectations.LON);
        assertThat(((Number) row.get("altitude_m")).intValue()).isEqualTo(GoldenExpectations.ALTITUDE);
        assertThat(((Number) row.get("speed_kmh")).doubleValue()).isEqualTo(GoldenExpectations.SPEED_KMH);
        assertThat(((Number) row.get("course")).intValue()).isEqualTo(GoldenExpectations.COURSE);
        assertThat(((Number) row.get("satellites")).intValue()).isEqualTo(GoldenExpectations.SATELLITES);
        assertThat(row.get("fix_valid")).isEqualTo(true);
        assertThat(((java.sql.Timestamp) row.get("device_time")).toInstant()).isEqualTo(time);

        JsonNode readings = json.readTree((String) row.get("readings"));
        StringBuilder mismatches = new StringBuilder();
        GoldenExpectations.READINGS.forEach((key, expected) -> {
            JsonNode value = readings.get(key);
            Object actual = value == null ? null : value.isNumber() ? value.numberValue() : value.isBoolean() ? value.asBoolean() : value.asText();
            if (actual == null || !GoldenExpectations.same(expected, actual)) {
                mismatches.append(key).append(": expected ").append(expected).append(", got ").append(actual).append('\n');
            }
        });
        assertThat(mismatches.toString()).as("readings after Traccar (forwarded JSON saved to " + golden + ")").isEmpty();
    }

    @Test
    void unregisteredTrackersAreRefusedByTheGateway() throws Exception {
        try (SimulatedTracker tracker = connect(newImei())) {
            assertThat(tracker.accepted()).isFalse();
        }
    }

    @Test
    void resentPacketsAreStoredOnce() throws Exception {
        String imei = newRegisteredTracker();
        Instant time = Instant.now().minusSeconds(90).truncatedTo(ChronoUnit.SECONDS);
        try (SimulatedTracker tracker = connect(imei)) {
            tracker.sendTwice(List.of(GoldenRecord.allPilotReadings(time)));
        }
        await("both forwards", () -> count(RAW, imei) >= 2);
        assertThat(count(POSITIONS, imei)).isEqualTo(1);
    }

    /** Feeder B: a record the forwarder lost is recovered from Traccar's own table. */
    @Test
    void tailerRecoversWhatTheForwarderLost() throws Exception {
        String imei = newRegisteredTracker();
        Instant time = Instant.now().minusSeconds(45).truncatedTo(ChronoUnit.SECONDS);
        try (SimulatedTracker tracker = connect(imei)) {
            tracker.send(List.of(GoldenRecord.allPilotReadings(time)));
        }
        await("the forwarded position", () -> count(POSITIONS, imei) == 1);
        // Simulate the loss: the app never stored it.
        systemDb.jdbc().sql("DELETE FROM position WHERE device_id = (SELECT id FROM device WHERE imei = :imei)")
                .param("imei", imei).update();

        String traccarRows = traccarDb.jdbc().sql("""
                        SELECT string_agg(p.id || ' ' || d.uniqueid || ' server=' || p.servertime || ' device=' || p.devicetime, '; ')
                        FROM tc_positions p JOIN tc_devices d ON d.id = p.deviceid WHERE d.uniqueid = :imei""")
                .param("imei", imei).query(String.class).optional().orElse("none");
        ReconciliationTailer.RunSummary summary = tailer.runOnce();
        String quarantine = systemDb.jdbc().sql("SELECT string_agg(reason, ',') FROM position_quarantine WHERE imei = :imei")
                .param("imei", imei).query(String.class).optional().orElse("none");
        assertThat(summary.recovered())
                .as("tailer %s; Traccar rows: %s; quarantine: %s; now UTC %s", summary, traccarRows, quarantine, Instant.now())
                .isGreaterThanOrEqualTo(1);
        assertThat(count(POSITIONS, imei)).isEqualTo(1);
        assertThat(systemDb.jdbc().sql("""
                        SELECT source FROM position p JOIN device d ON d.id = p.device_id WHERE d.imei = :imei""")
                .param("imei", imei).query(String.class).single()).isEqualTo("TRACCAR_TAILER");
        // A second run finds nothing new.
        assertThat(tailer.runOnce().recovered()).isZero();
    }

    // ---- Audit of December 2026: the tailer's cursor ------------------------------------------------------------

    @Autowired
    private com.intrafleettech.ingest.TelemetrySink telemetrySink;
    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    /** A second tailer over the same tables and cursor, with a production-like lag (the application's own has none). */
    private ReconciliationTailer tailerWithLag(Duration lag) {
        var p = properties;
        var ingest = new com.intrafleettech.config.IftProperties.Ingest(p.ingest().sharedSecret(),
                new com.intrafleettech.config.IftProperties.Tailer(true, Duration.ofHours(1), lag, 1000, 1000),
                p.ingest().forwardConcurrency());
        var custom = new com.intrafleettech.config.IftProperties(p.db(), p.traccar(), ingest, p.gateway(), p.auth(),
                p.bootstrap(), p.cors(), p.processing(), p.commands());
        return new ReconciliationTailer(traccarDb, systemDb, telemetrySink, commandService, objectMapper, custom, java.time.Clock.systemUTC(),
                meterRegistry);
    }

    /** Rows written straight into Traccar's table, as Traccar would; returns the ids, in order. */
    private List<Long> insertTraccarRows(String imei, String serverTimeSql, Instant firstDeviceTime, int rows) throws Exception {
        List<Long> ids = new java.util.ArrayList<>();
        try (var su = superuser("traccar"); var st = su.prepareStatement("""
                INSERT INTO tc_positions (protocol, deviceid, servertime, devicetime, fixtime, valid, latitude, longitude,
                                          altitude, speed, course, attributes)
                SELECT 'teltonika', (SELECT id FROM tc_devices WHERE uniqueid = ?), %s,
                       CAST(? AS timestamp) + g * interval '1 second', CAST(? AS timestamp) + g * interval '1 second',
                       true, -17.8, 31.0, 1400, 0, 0, '{"sat":9,"event":0,"priority":0}'
                FROM generate_series(0, ? - 1) g
                RETURNING id""".formatted(serverTimeSql))) {
            String first = java.time.LocalDateTime.ofInstant(firstDeviceTime, java.time.ZoneOffset.UTC).toString();
            st.setString(1, imei);
            st.setString(2, first);
            st.setString(3, first);
            st.setInt(4, rows);
            try (var rs = st.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        ids.sort(null);
        return ids;
    }

    private long cursor() {
        return systemDb.jdbc().sql("SELECT value FROM ingest_cursor WHERE name = :n").param("n", ReconciliationTailer.CURSOR)
                .query(Long.class).optional().orElse(0L);
    }

    /**
     * Under load Traccar gives a young row a lower id than older rows (the server time is set when a packet is
     * decoded, the id when each record is stored). The tailer must wait at such a row, not step over it: stepped
     * over by more than the overlap, it would never be read.
     */
    @Test
    void tailerNeverPassesARowThatIsNotOldEnoughYet() throws Exception {
        String imei = newRegisteredTracker();
        tailer.runOnce();
        Instant base = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        String utcNow = "(now() AT TIME ZONE 'utc')";
        // Rows other tests wrote a moment ago are young too, and the tailer would rightly wait at them: age them.
        try (var su = superuser("traccar"); var st = su.createStatement()) {
            st.execute("UPDATE tc_positions SET servertime = servertime - interval '10 minutes' WHERE servertime > "
                    + utcNow + " - interval '5 minutes'");
        }
        long young = insertTraccarRows(imei, utcNow, base, 1).getFirst();
        List<Long> old = insertTraccarRows(imei, utcNow + " - interval '5 minutes'", base.plusSeconds(1), 1500);
        assertThat(old.getFirst()).isGreaterThan(young);

        ReconciliationTailer lagging = tailerWithLag(Duration.ofSeconds(60));
        ReconciliationTailer.RunSummary first = lagging.runOnce();
        assertThat(first.cursor()).as("the cursor waits below the young row").isLessThan(young);
        assertThat(cursor()).isLessThan(young);
        assertThat(count(POSITIONS, imei)).isZero();

        // The young row comes of age: now everything is read, the row that would have been skipped included.
        try (var su = superuser("traccar"); var st = su.createStatement()) {
            st.execute("UPDATE tc_positions SET servertime = " + utcNow + " - interval '5 minutes' WHERE id = " + young);
        }
        ReconciliationTailer.RunSummary second = lagging.runOnce();
        assertThat(second.recovered()).isEqualTo(1501);
        assertThat(count(POSITIONS, imei)).isEqualTo(1501);
        assertThat(cursor()).isEqualTo(old.getLast());
        // Reading the overlap again costs nothing and stores nothing.
        assertThat(lagging.runOnce().recovered()).isZero();
        assertThat(tailer.runOnce().recovered()).isZero();
    }

    /** Traccar's database restored from a backup, or created afresh: its ids start again below the cursor. */
    @Test
    void tailerStartsAgainWhenTraccarsIdsFallBehindTheCursor() throws Exception {
        String imei = newRegisteredTracker();
        tailer.runOnce();
        long before = cursor();
        Instant base = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        insertTraccarRows(imei, "(now() AT TIME ZONE 'utc') - interval '5 minutes'", base, 3);
        // As if the cursor came from a database that had got much further than this one.
        systemDb.jdbc().sql("UPDATE ingest_cursor SET value = :v WHERE name = :n")
                .param("v", before + 5_000_000).param("n", ReconciliationTailer.CURSOR).update();

        ReconciliationTailer.RunSummary summary = tailer.runOnce();

        assertThat(count(POSITIONS, imei)).as("rows with ids below the old cursor are read").isEqualTo(3);
        assertThat(summary.cursor()).isLessThan(before + 5_000_000);
        assertThat(cursor()).isEqualTo(summary.cursor());
    }

    /** If Traccar ran in another time zone, every record would be stored a second time, hours apart. */
    @Test
    void tailerRefusesTimestampsFromAnotherTimeZone() throws Exception {
        String imei = newRegisteredTracker();
        tailer.runOnce();
        Instant base = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        long shifted = insertTraccarRows(imei, "(now() AT TIME ZONE 'utc') + interval '2 hours'", base, 1).getFirst();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> tailer.runOnce())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("UTC");
            assertThat(count(POSITIONS, imei)).isZero();
        } finally {
            try (var su = superuser("traccar"); var st = su.createStatement()) {
                st.execute("DELETE FROM tc_positions WHERE id = " + shifted);
            }
        }
        assertThat(tailer.runOnce().recovered()).as("works again once the cause is gone").isZero();
    }

    @Test
    void theGatewayAccountIsAnAdministratorAndNobodyElseCanRegister() {
        traccarClient.ensureAdminAccount(); // throws unless the account is an administrator
        JsonNode server = traccarAdmin().get().uri("/api/server").retrieve().body(JsonNode.class);
        assertThat(server.path("registration").asBoolean(true)).as("Traccar's open registration").isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> org.springframework.web.client.RestClient.create()
                        .post().uri("http://" + TRACCAR.getHost() + ":" + TRACCAR_API_PORT + "/api/users")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body(Map.of("name", "intruder", "email", "intruder@test.invalid", "password", "intruder-password"))
                        .retrieve().toBodilessEntity())
                .isInstanceOf(org.springframework.web.client.RestClientResponseException.class);
    }

    // ---- Hardening (P2-7, P2-8) ----------------------------------------------------------------------------------

    @Autowired
    private TraccarClient traccarClient;
    @Autowired
    private com.intrafleettech.config.IftProperties properties;

    private static final List<String> ROUTES = List.of("harare-beitbridge", "harare-mutare", "harare-chirundu",
            "harare-bulawayo", "bulawayo-victoria-falls");

    /**
     * Normal driving from {@code start}, leg after leg (30 minutes' rest between legs), until there are
     * {@code records} records (when > 0) or the records cover {@code span} (when given). Oldest first.
     */
    private static List<AvlRecord> drive(Instant start, int intervalSeconds, long seed, int records, Duration span) {
        List<AvlRecord> all = new java.util.ArrayList<>();
        Instant legStart = start;
        for (int leg = 0; (records > 0 && all.size() < records) || (span != null && legStart.isBefore(start.plus(span))); leg++) {
            List<AvlRecord> legRecords = ScenarioGenerator.generate(Scenario.NORMAL, TrackerModel.FMC150,
                    Route.classpath(ROUTES.get((int) ((seed + leg) % ROUTES.size()))), legStart, intervalSeconds, seed * 31 + leg);
            all.addAll(legRecords);
            legStart = Instant.ofEpochMilli(legRecords.getLast().timestampMillis()).plus(30, ChronoUnit.MINUTES);
        }
        var stream = all.stream();
        if (span != null) {
            long end = start.plus(span).toEpochMilli();
            stream = stream.filter(r -> r.timestampMillis() < end);
        }
        if (records > 0) {
            stream = stream.limit(records);
        }
        return stream.toList();
    }

    private static long distinct(List<AvlRecord> records) {
        return records.stream().map(r -> r.timestampMillis() + "/" + r.eventIoId()).distinct().count();
    }

    /** Connects, retrying while Traccar is down or restarting, until Traccar accepts the IMEI. */
    private SimulatedTracker connectWhenAccepted(String imei) throws InterruptedException {
        return connectWhenAccepted(imei, Duration.ofSeconds(15));
    }

    private SimulatedTracker connectWhenAccepted(String imei, Duration ackTimeout) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMinutes(4).toNanos();
        while (true) {
            try {
                SimulatedTracker tracker = SimulatedTracker.connect(TRACCAR.getHost(), TRACCAR_TCP_PORT, imei, ackTimeout);
                if (tracker.accepted()) {
                    return tracker;
                }
                tracker.close();
            } catch (IOException e) {
                // Traccar not listening yet
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Traccar did not accept " + imei + " again");
            }
            Thread.sleep(1000);
        }
    }

    /**
     * Sends like a real tracker: packets oldest first; when the connection breaks, reconnects and resends the packet
     * that was not acknowledged. {@code halfway} runs once, before the first packet of the second half.
     */
    private void sendLikeATracker(String imei, List<AvlRecord> records, int perPacket, Duration pause, Runnable halfway)
            throws Exception {
        sendLikeATracker(imei, records, perPacket, pause, halfway, 0, Duration.ofSeconds(15), null);
    }

    /**
     * As above, and: every {@code duplicateEvery}-th packet is sent twice; an acknowledgement slower than
     * {@code ackTimeout} counts as a broken connection (reconnect, resend), as on a real device. Resends are
     * counted in {@code resends} when given.
     */
    private void sendLikeATracker(String imei, List<AvlRecord> records, int perPacket, Duration pause, Runnable halfway,
                                  int duplicateEvery, Duration ackTimeout, java.util.concurrent.atomic.AtomicLong resends)
            throws Exception {
        int packets = (records.size() + perPacket - 1) / perPacket;
        SimulatedTracker tracker = connectWhenAccepted(imei, ackTimeout);
        try {
            for (int packet = 0; packet < packets; packet++) {
                if (halfway != null && packet == packets / 2) {
                    halfway.run();
                }
                List<AvlRecord> records1 = records.subList(packet * perPacket, Math.min(records.size(), (packet + 1) * perPacket));
                boolean twice = duplicateEvery > 0 && packet % duplicateEvery == duplicateEvery - 1;
                while (true) {
                    try {
                        if (twice) {
                            tracker.sendTwice(records1);
                        } else {
                            tracker.send(records1);
                        }
                        break;
                    } catch (IOException e) {
                        if (resends != null) {
                            resends.incrementAndGet();
                        }
                        tracker.close();
                        tracker = connectWhenAccepted(imei, ackTimeout);
                    }
                }
                if (pause != null && !pause.isZero()) {
                    Thread.sleep(pause.toMillis());
                }
            }
        } finally {
            tracker.close();
        }
    }

    private record Progress(int tailerRuns, long recovered, Duration took) {
    }

    /** Waits until every tracker has its expected records, running the tailer every 10 s as the scheduler would. */
    private Progress awaitAllStored(Map<String, Long> expected, Duration timeout) throws InterruptedException {
        long started = System.nanoTime();
        long deadline = started + timeout.toNanos();
        long nextTailerRun = started + Duration.ofSeconds(10).toNanos();
        int runs = 0;
        long recovered = 0;
        while (System.nanoTime() < deadline
                && expected.entrySet().stream().anyMatch(e -> count(POSITIONS, e.getKey()) < e.getValue())) {
            Thread.sleep(1000);
            if (System.nanoTime() > nextTailerRun) {
                recovered += tailer.runOnce().recovered();
                runs++;
                nextTailerRun = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            }
        }
        return new Progress(runs, recovered, Duration.ofNanos(System.nanoTime() - started));
    }

    private Instant latestDeviceTime(String imei) {
        return systemDb.jdbc().sql("""
                        SELECT dl.device_time FROM device_latest dl JOIN device d ON d.id = dl.device_id WHERE d.imei = :imei""")
                .param("imei", imei).query(java.sql.Timestamp.class).single().toInstant();
    }

    private long traccarRows(String imei) {
        return traccarDb.jdbc().sql("""
                        SELECT count(*) FROM tc_positions p JOIN tc_devices d ON d.id = p.deviceid WHERE d.uniqueid = :imei""")
                .param("imei", imei).query(Long.class).single();
    }

    private static java.sql.Connection superuser(String database) throws java.sql.SQLException {
        return java.sql.DriverManager.getConnection(TestDatabase.url(database), TestDatabase.POSTGRES.getUsername(),
                TestDatabase.POSTGRES.getPassword());
    }

    private static org.springframework.web.client.RestClient traccarAdmin() {
        return org.springframework.web.client.RestClient.builder()
                .baseUrl("http://" + TRACCAR.getHost() + ":" + TRACCAR_API_PORT)
                .defaultHeaders(h -> h.setBasicAuth("gateway@test.invalid", "gateway-test-password"))
                .build();
    }

    @Test
    void tailerChecksTraccarsSchema() {
        assertThat(ReconciliationTailer.schemaProblems(traccarDb.jdbc())).isEmpty();
        // The application's own database has no Traccar tables: the check must say so, not pass.
        assertThat(ReconciliationTailer.schemaProblems(systemDb.jdbc()))
                .containsExactly("tc_devices is missing", "tc_positions is missing");
    }

    /** P2-3: the sync job repairs a registration deleted in Traccar and reports devices we do not know. */
    @Test
    void syncRepairsADeviceDeletedInTraccar() throws Exception {
        String imei = newRegisteredTracker();
        long before = systemDb.jdbc().sql("SELECT traccar_device_id FROM device WHERE imei = :imei")
                .param("imei", imei).query(Long.class).single();
        traccarAdmin().delete().uri("/api/devices/{id}", before).retrieve().toBodilessEntity();
        try (SimulatedTracker tracker = connect(imei)) {
            assertThat(tracker.accepted()).as("refused once deleted in Traccar").isFalse();
        }
        String stranger = newImei();
        traccarAdmin().post().uri("/api/devices").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(Map.of("name", "bench unit", "uniqueId", stranger)).retrieve().toBodilessEntity();

        TraccarSync.SyncSummary summary = new TraccarSync(systemDb, traccarClient).sync();

        assertThat(summary.failed()).isFalse();
        assertThat(summary.repaired()).isGreaterThanOrEqualTo(1);
        assertThat(summary.unknown()).contains(stranger).doesNotContain(imei);
        long after = systemDb.jdbc().sql("SELECT traccar_device_id FROM device WHERE imei = :imei")
                .param("imei", imei).query(Long.class).single();
        assertThat(after).isNotEqualTo(before);
        try (SimulatedTracker tracker = connect(imei)) {
            assertThat(tracker.accepted()).as("accepted again after the sync").isTrue();
        }
        traccarAdmin().put().uri("/api/devices/{id}", traccarClient.findByUniqueId(stranger).orElseThrow().id())
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(Map.of("id", traccarClient.findByUniqueId(stranger).orElseThrow().id(), "name", "bench unit",
                        "uniqueId", stranger, "disabled", true))
                .retrieve().toBodilessEntity();
    }

    /**
     * P2-7 done-when, shortened: the app stops (requests in flight are cut) while the tracker keeps sending; after
     * the restart every record is stored within 2 minutes, none twice.
     */
    @Test
    void appStoppedWhileTheTrackerKeepsSending() throws Exception {
        String imei = newRegisteredTracker();
        List<AvlRecord> records = drive(Instant.now().minus(4, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS), 30, 7, 300, null);
        sendLikeATracker(imei, records.subList(0, 150), 10, Duration.ZERO, null);
        APP.down();
        try {
            sendLikeATracker(imei, records.subList(150, records.size()), 10, Duration.ZERO, null);
            Thread.sleep(5000); // Traccar keeps failing and retrying meanwhile
        } finally {
            APP.up();
        }
        Progress progress = awaitAllStored(Map.of(imei, distinct(records)), Duration.ofMinutes(2));
        assertThat(count(POSITIONS, imei)).as("all records within 2 minutes of the restart").isEqualTo(distinct(records));
        assertThat(latestDeviceTime(imei)).isEqualTo(Instant.ofEpochMilli(records.getLast().timestampMillis()));
        System.out.printf("App restart: %d records complete %d s after restart (tailer runs %d, recovered %d)%n",
                records.size(), progress.took().toSeconds(), progress.tailerRuns(), progress.recovered());
    }

    /**
     * The app dies in the middle of a tailer batch (a trigger fails the 201st row of the second page): the second
     * page is rolled back whole, the first stays, and the next run completes the set without doubling anything.
     */
    @Test
    void crashInTheMiddleOfATailerBatch() throws Exception {
        String imei = newRegisteredTracker();
        int batchSize = properties.ingest().tailer().batchSize();
        List<AvlRecord> records = drive(Instant.now().minus(8, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS), 10, 11,
                batchSize + 500, null);
        long deviceId = systemDb.jdbc().sql("SELECT id FROM device WHERE imei = :imei").param("imei", imei).query(Long.class).single();
        AvlRecord crashAt = records.get(batchSize + 200);
        APP.down(); // nothing is forwarded: only the tailer can deliver these records
        try (var su = superuser("ift"); var st = su.createStatement()) {
            sendLikeATracker(imei, records, 50, Duration.ZERO, null);
            await("Traccar to store every record", () -> traccarRows(imei) == records.size());
            long firstId = traccarDb.jdbc().sql("""
                            SELECT min(p.id) FROM tc_positions p JOIN tc_devices d ON d.id = p.deviceid WHERE d.uniqueid = :imei""")
                    .param("imei", imei).query(Long.class).single();
            // Start the next run exactly at this tracker's first row, so its pages are rows 1-1000 and 1001-1500.
            systemDb.jdbc().sql("""
                            INSERT INTO ingest_cursor (name, value) VALUES (:n, :v)
                            ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_at = now()""")
                    .param("n", ReconciliationTailer.CURSOR).param("v", firstId - 1 + properties.ingest().tailer().overlap())
                    .update();
            st.execute("""
                    CREATE FUNCTION test_crash_mid_batch() RETURNS trigger LANGUAGE plpgsql AS $f$
                    BEGIN
                        IF NEW.device_id = %d AND NEW.device_time = '%s'::timestamptz THEN
                            RAISE EXCEPTION 'simulated crash in the middle of a batch';
                        END IF;
                        RETURN NEW;
                    END $f$""".formatted(deviceId, Instant.ofEpochMilli(crashAt.timestampMillis())));
            st.execute("CREATE TRIGGER test_crash_mid_batch BEFORE INSERT ON position FOR EACH ROW EXECUTE FUNCTION test_crash_mid_batch()");
            try {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> tailer.runOnce())
                        .hasMessageContaining("simulated crash");
                assertThat(count(POSITIONS, imei)).as("first page committed, second rolled back whole").isEqualTo(batchSize);
            } finally {
                st.execute("DROP TRIGGER IF EXISTS test_crash_mid_batch ON position");
                st.execute("DROP FUNCTION IF EXISTS test_crash_mid_batch()");
            }
            ReconciliationTailer.RunSummary rerun = tailer.runOnce();
            assertThat(count(POSITIONS, imei)).isEqualTo(distinct(records));
            assertThat(rerun.recovered()).isEqualTo(distinct(records) - batchSize);
            assertThat(tailer.runOnce().recovered()).as("nothing left to recover").isZero();
        } finally {
            APP.up();
        }
    }

    /** Traccar restarted (as on an upgrade) while a tracker is sending: the tracker reconnects and resends. */
    @Test
    void traccarRestartedMidStream() throws Exception {
        String imei = newRegisteredTracker();
        List<AvlRecord> records = drive(Instant.now().minus(6, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS), 30, 13, 600, null);
        java.util.concurrent.CompletableFuture<Void> restarted = new java.util.concurrent.CompletableFuture<>();
        sendLikeATracker(imei, records, 10, Duration.ofMillis(200), () -> Thread.ofVirtual().start(() -> {
            try {
                TRACCAR.getDockerClient().restartContainerCmd(TRACCAR.getContainerId()).withTimeout(30).exec();
                restarted.complete(null);
            } catch (Throwable e) {
                restarted.completeExceptionally(e);
            }
        }));
        restarted.get(4, java.util.concurrent.TimeUnit.MINUTES);
        Progress progress = awaitAllStored(Map.of(imei, distinct(records)), Duration.ofMinutes(3));
        assertThat(count(POSITIONS, imei))
                .as("stored after a Traccar restart; Traccar itself holds %d rows", traccarRows(imei))
                .isEqualTo(distinct(records));
        System.out.printf("Traccar restart: %d records complete (tailer runs %d, recovered %d)%n",
                records.size(), progress.tailerRuns(), progress.recovered());
    }

    /**
     * P2-8: a tracker back from a long outage uploads its backlog, oldest first, 50 per packet. 2,000 records in a
     * normal build; the plan's 10,000 with -DargLine=-Dbacklog.records=10000 (passed 2026-12-10, see progress.md).
     */
    @Test
    void backlogUploadedOldestFirst() throws Exception {
        int size = Integer.getInteger("backlog.records", 2000);
        String imei = newRegisteredTracker();
        List<AvlRecord> records = drive(Instant.now().minus(23, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS), 5, 17, size, null);
        assertThat(records).hasSize(size);
        long started = System.nanoTime();
        sendLikeATracker(imei, records, 50, Duration.ZERO, null);
        long uploaded = System.nanoTime();
        Progress progress = awaitAllStored(Map.of(imei, distinct(records)), Duration.ofMinutes(5));
        assertThat(count(POSITIONS, imei)).isEqualTo(distinct(records));
        System.out.printf("Backlog: %d records uploaded in %d s (%.1f per second), all stored %d s later (tailer runs %d, recovered %d)%n",
                size, Duration.ofNanos(uploaded - started).toSeconds(), size * 1e9 / (uploaded - started),
                progress.took().toSeconds(), progress.tailerRuns(), progress.recovered());
        assertThat(latestDeviceTime(imei)).isEqualTo(Instant.ofEpochMilli(records.getLast().timestampMillis()));
    }

    /** P2-8: a live record first, then an older backlog; the latest position must not move backwards. */
    @Test
    void outOfOrderArrivalThroughTraccar() throws Exception {
        String imei = newRegisteredTracker();
        Instant now = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS);
        sendLikeATracker(imei, List.of(GoldenRecord.allPilotReadings(now)), 1, Duration.ZERO, null);
        await("the live record", () -> count(POSITIONS, imei) == 1);
        List<AvlRecord> older = drive(now.minus(6, ChronoUnit.HOURS), 30, 19, 200, null);
        sendLikeATracker(imei, older, 20, Duration.ZERO, null);
        awaitAllStored(Map.of(imei, distinct(older) + 1), Duration.ofMinutes(2));
        assertThat(count(POSITIONS, imei)).isEqualTo(distinct(older) + 1);
        assertThat(latestDeviceTime(imei)).isEqualTo(now);
    }

    /**
     * Soak (P2-8), excluded from normal builds. Each tracker uploads {@code soak.hours} of driving (30 s interval)
     * at the same time as the others, through Traccar, every fifth packet resent. Nothing may be lost or doubled.
     * Run: mvn verify -pl app -am -Dgroups=soak -Dift.test.excluded=none -Dtest=TraccarGatewayTest
     *      -Dsurefire.failIfNoSpecifiedTests=false "-DargLine=-Dsoak.trackers=50 -Dsoak.hours=24"
     */
    @Test
    @org.junit.jupiter.api.Tag("soak")
    void trackersInParallel() throws Exception {
        int trackers = Integer.getInteger("soak.trackers", 20);
        int hours = Integer.getInteger("soak.hours", 24);
        List<String> imeis = new java.util.ArrayList<>();
        for (int i = 0; i < trackers; i++) {
            imeis.add(newRegisteredTracker());
        }
        Instant start = Instant.now().minus(hours + 2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        // Processing runs beside the upload, as in production: two workers going round the trackers once a second.
        List<Long> devices = systemDb.jdbc().sql("SELECT id FROM device WHERE imei IN (:imeis) ORDER BY id")
                .param("imeis", imeis).query(Long.class).list();
        java.util.concurrent.atomic.AtomicBoolean processing = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.ConcurrentLinkedQueue<Throwable> processingFailures = new java.util.concurrent.ConcurrentLinkedQueue<>();
        java.util.concurrent.atomic.AtomicLong processingRuns = new java.util.concurrent.atomic.AtomicLong();
        List<Thread> workers = new java.util.ArrayList<>();
        for (int w = 0; w < 2; w++) {
            int worker = w;
            workers.add(Thread.ofPlatform().name("soak-processing-" + w).start(() -> {
                while (processing.get()) {
                    for (int i = worker; i < devices.size() && processing.get(); i += 2) {
                        try {
                            if (processor.process(devices.get(i)).outcome() == com.intrafleettech.processing.DeviceProcessor.Outcome.DONE) {
                                processingRuns.incrementAndGet();
                            }
                        } catch (Throwable e) {
                            processingFailures.add(e);
                        }
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }));
        }
        Map<String, Long> expected = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicLong resends = new java.util.concurrent.atomic.AtomicLong();
        long sendStarted = System.nanoTime();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<?>> runs = new java.util.ArrayList<>();
            for (int i = 0; i < trackers; i++) {
                String imei = imeis.get(i);
                long seed = i;
                runs.add(pool.submit(() -> {
                    List<AvlRecord> records = drive(start, 30, seed, 0, Duration.ofHours(hours));
                    expected.put(imei, distinct(records));
                    // Like a device: an acknowledgement slower than 60 s means reconnect and resend that packet.
                    sendLikeATracker(imei, records, 50, Duration.ZERO, null, 5, Duration.ofSeconds(60), resends);
                    return null;
                }));
            }
            for (var run : runs) {
                run.get();
            }
        }
        long total = expected.values().stream().mapToLong(Long::longValue).sum();
        Duration sending = Duration.ofNanos(System.nanoTime() - sendStarted);
        Progress progress = awaitAllStored(expected, Duration.ofSeconds(Long.getLong("soak.wait", 300 + total / 40)));
        double throttled = meterRegistry.counter("ift.ingest.forward.throttled").count();
        System.out.printf("Soak: %d trackers x %d h, %d unique records; upload %d s, then complete after %d s; "
                        + "forwards throttled %.0f; tailer runs %d recovered %d; packets resent after timeouts %d%n",
                trackers, hours, total, sending.toSeconds(), progress.took().toSeconds(), throttled,
                progress.tailerRuns(), progress.recovered(), resends.get());
        for (String imei : imeis) {
            System.out.printf("Soak %s: expected %d, in Traccar %d, stored %d%n", imei, expected.get(imei),
                    traccarRows(imei), count(POSITIONS, imei));
        }
        boolean mismatch = imeis.stream().anyMatch(imei -> count(POSITIONS, imei) != expected.get(imei).longValue());
        if (mismatch) { // diagnostics only when something was lost: Traccar's table, chunks and its own log
            try (var su = java.sql.DriverManager.getConnection(com.intrafleettech.support.TestDatabase.url("traccar"),
                    com.intrafleettech.support.TestDatabase.POSTGRES.getUsername(),
                    com.intrafleettech.support.TestDatabase.POSTGRES.getPassword());
                 var st = su.createStatement()) {
                for (String q : List.of(
                        "SELECT 'su total=' || count(*) || ' minid=' || coalesce(min(id),0) || ' maxid=' || coalesce(max(id),0) || ' minfix=' || coalesce(min(fixtime)::text,'-') FROM tc_positions",
                        "SELECT 'su per device: ' || string_agg(deviceid || ':' || n, ' ') FROM (SELECT deviceid, count(*) n FROM tc_positions GROUP BY 1 ORDER BY 1) x",
                        "SELECT 'devices: ' || string_agg(id || '=' || uniqueid || '/pos' || coalesce(positionid,0), ' ') FROM tc_devices",
                        "SELECT 'chunks: ' || string_agg(chunk_name || '[' || range_start || ']', ' ') FROM timescaledb_information.chunks WHERE hypertable_name='tc_positions'",
                        "SELECT 'db settings: ' || coalesce(string_agg(array_to_string(setconfig, ','), ';'),'-') FROM pg_db_role_setting")) {
                    try (var rs = st.executeQuery(q)) {
                        while (rs.next()) {
                            System.out.println("Soak diag " + rs.getString(1));
                        }
                    } catch (Exception e) {
                        System.out.println("Soak diag failed " + q + ": " + e.getMessage());
                    }
                }
            }
            String traccarLog = TRACCAR.execInContainer("sh", "-c", "cat /opt/traccar/logs/tracker-server.log 2>&1 | grep -v ' INFO:' | tail -c 20000").getStdout();
            traccarLog.lines().filter(l -> !l.isBlank())
                    .distinct().limit(40).forEach(l -> System.out.println("Soak traccar " + l));
            System.out.println("Soak diag reader total=" + traccarDb.jdbc().sql("SELECT count(*) FROM tc_positions").query(Long.class).single()
                    + " skipping=" + traccarDb.jdbc().sql("SELECT current_setting('timescaledb.enable_chunk_skipping', true)").query(String.class).single());
        }
        for (String imei : imeis) {
            assertThat(count(POSITIONS, imei)).as(imei).isEqualTo(expected.get(imei).longValue());
        }
        try {
            processingKeepsUp(imeis, devices, total, processing, workers, processingRuns);
        } finally {
            processing.set(false);
        }
        assertThat(processingFailures).as("processing runs that failed beside the upload").isEmpty();
    }

    @Autowired
    private com.intrafleettech.processing.DeviceProcessor processor;

    private static final String BEHIND = """
            SELECT count(*) FROM device d LEFT JOIN device_state s ON s.device_id = d.id
            WHERE d.imei IN (:imeis) AND (
                COALESCE(s.last_processed_seq, 0) < (SELECT COALESCE(max(p.ingest_seq), 0) FROM position p WHERE p.device_id = d.id)
                OR EXISTS (SELECT 1 FROM processing_request r WHERE r.device_id = d.id))""";

    /** The trackers' trips or events, without what the clock raises (OFFLINE). */
    private String derived(String table, List<String> imeis) {
        String notClockRaised = table.equals("event") ? " AND t.type <> 'OFFLINE'" : "";
        return systemDb.jdbc().sql("SELECT COALESCE(jsonb_agg(to_jsonb(t) - 'generation' - 'updated_at' ORDER BY t.device_id, "
                        + "t.start_time, t.id), '[]'::jsonb)::text FROM " + table
                        + " t JOIN device d ON d.id = t.device_id WHERE d.imei IN (:imeis)" + notClockRaised)
                .param("imeis", imeis).query(String.class).single();
    }

    /**
     * Phase 3 part of the soak: processing, which ran beside the upload, catches up with every tracker; then
     * everything is derived again from nothing for every tracker and must come out the same (P3-8).
     */
    private void processingKeepsUp(List<String> imeis, List<Long> devices, long total,
                                   java.util.concurrent.atomic.AtomicBoolean processing, List<Thread> workers,
                                   java.util.concurrent.atomic.AtomicLong runs) throws Exception {
        long started = System.nanoTime();
        long deadline = started + Duration.ofSeconds(Long.getLong("soak.processing.wait", 600)).toNanos();
        while (System.nanoTime() < deadline
                && systemDb.jdbc().sql(BEHIND).param("imeis", imeis).query(Long.class).single() > 0) {
            Thread.sleep(1000);
        }
        long behind = systemDb.jdbc().sql(BEHIND).param("imeis", imeis).query(Long.class).single();
        Duration caughtUp = Duration.ofNanos(System.nanoTime() - started);
        long tripCount = systemDb.jdbc().sql("SELECT count(*) FROM trip t JOIN device d ON d.id = t.device_id WHERE d.imei IN (:imeis)")
                .param("imeis", imeis).query(Long.class).single();
        long rewinds = systemDb.jdbc().sql("SELECT COALESCE(sum(s.rewinds), 0) FROM device_state s JOIN device d ON d.id = s.device_id WHERE d.imei IN (:imeis)")
                .param("imeis", imeis).query(Long.class).single();
        assertThat(behind).as("trackers that processing has not caught up with").isZero();
        assertThat(tripCount).as("trips").isGreaterThanOrEqualTo(imeis.size());

        // The workers stop; from here this thread is the only one processing.
        processing.set(false);
        for (Thread worker : workers) {
            worker.join(60_000);
        }
        String trips = derived("trip", imeis);
        String events = derived("event", imeis);
        long again = System.nanoTime();
        long replayed = 0;
        for (long device : devices) {
            processor.request(device, null, "soak");
            replayed += processor.process(device, true).positions();
        }
        Duration rederive = Duration.ofNanos(System.nanoTime() - again);
        System.out.printf("Soak processing: caught up %d s after the last position was stored; %d runs and %d rewinds beside "
                        + "the upload; %d trips; all %d trackers derived again from nothing in %d ms (%d positions)%n",
                caughtUp.toSeconds(), runs.get(), rewinds, tripCount, devices.size(), rederive.toMillis(), replayed);
        assertThat(replayed).as("positions replayed").isPositive().isLessThanOrEqualTo(total);
        assertThat(derived("trip", imeis)).as("trips after deriving everything again").isEqualTo(trips);
        assertThat(derived("event", imeis)).as("events after deriving everything again").isEqualTo(events);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
