package com.intrafleettech.reports;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.simulator.ScenarioGenerator;
import com.intrafleettech.support.FleetTestSupport;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The optional AI summary of a report, with a local stand-in for the AI provider: what is sent, what is kept
 * back, who may ask, and that an answer is paid for once. No request leaves this machine.
 */
class ReportInsightsTest extends FleetTestSupport {

    private record Call(String path, String apiKey, String beta, String body) {
    }

    private static final List<Call> CALLS = new CopyOnWriteArrayList<>();
    private static volatile int status = 200;
    private static volatile String answer = "Driver 1 drove the most. Driver 12 is nobody.";
    private static final HttpServer PROVIDER;

    static {
        try {
            PROVIDER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        PROVIDER.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // The SDK chooses the header the key travels in; either way it is a header, never the body.
            String key = exchange.getRequestHeaders().getFirst("x-api-key");
            if (key == null) {
                key = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")).replaceFirst("^Bearer ", "");
            }
            CALLS.add(new Call(exchange.getRequestURI().getPath(), key,
                    String.join(",", exchange.getRequestHeaders().getOrDefault("anthropic-beta", List.of())), body));
            String response = status == 200 ? """
                    {"id":"msg_test","type":"message","role":"assistant","model":"claude-opus-5-5",
                     "content":[{"type":"text","text":%s}],"stop_reason":"end_turn","stop_sequence":null,
                     "usage":{"input_tokens":1200,"output_tokens":80}}""".formatted(quote(answer))
                    : "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"no\"}}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        PROVIDER.start();
    }

    private static String quote(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("ift.ai.api-key", () -> "test-key-not-real");
        registry.add("ift.ai.base-url", () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort());
        registry.add("ift.ai.daily-limit", () -> "3");
    }

    @BeforeEach
    void reset() {
        CALLS.clear();
        status = 200;
        answer = "Driver 1 drove the most. Driver 12 is nobody.";
    }

    private static Map<String, Object> period() {
        LocalDate yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        return Map.of("from", yesterday.minusDays(1).toString(), "to", yesterday.plusDays(2).toString());
    }

    private static Map<String, Object> question(String question) {
        Map<String, Object> request = new java.util.HashMap<>(period());
        request.put("question", question);
        return request;
    }

    private void switchOn(TenantFixture tenant) throws Exception {
        body(perform(put("/api/v1/platform/tenants/" + tenant.tenantId() + "/reporting"), platformToken(), Map.of("aiReports", true)));
    }

    /** A client with a day of driving, a driver called Tendai on the afternoon's trip, and a vehicle with a name. */
    private Fleet fleetWithADriver(String name) throws Exception {
        TenantFixture tenant = newTenant(name);
        Fleet fleet = fleet(tenant, Map.of("name", "Blue Scania"));
        ingest(day(fleet.imei()));
        process(fleet.deviceId());
        String token = tenant.adminToken();
        long tendai = body(perform(post("/api/v1/drivers"), token, Map.of("name", "Tendai Moyo", "phone", "+263771234567",
                "licenceNo", "LIC-778899"))).get("id").asLong();
        String tagB = String.format("%016X", ScenarioGenerator.DRIVER_TAG_B);
        for (JsonNode tag : body(perform(get("/api/v1/tags?unassigned=true"), token))) {
            if (tag.get("tagId").asText().equals(tagB)) {
                body(perform(put("/api/v1/tags/" + tag.get("id").asLong() + "/driver"), token, Map.of("driverId", tendai)));
            }
        }
        return fleet;
    }

    @Test
    void summariesAreOffUntilStaffSwitchThemOnForTheClient() throws Exception {
        TenantFixture tenant = newTenant("AI off");
        String token = tenant.adminToken();
        JsonNode off = body(perform(get("/api/v1/reports/insights/status"), token));
        assertThat(off.get("available").asBoolean()).isFalse();
        assertThat(off.get("reason").asText()).contains("switched off");
        assertThat(status(perform(post("/api/v1/reports/insights"), token, period()))).isEqualTo(409);
        assertThat(CALLS).as("nothing was sent").isEmpty();

        switchOn(tenant);
        assertThat(body(perform(get("/api/v1/reports/insights/status"), token)).get("available").asBoolean()).isTrue();
        // Asking costs money: not for read-only users. They still see whether the feature exists.
        String viewer = newUserToken(tenant, "VIEWER");
        assertThat(status(perform(post("/api/v1/reports/insights"), viewer, period()))).isEqualTo(403);
        assertThat(body(perform(get("/api/v1/reports/insights/status"), viewer)).get("available").asBoolean()).isTrue();
        assertThat(status(perform(post("/api/v1/reports/insights"), null, period()))).isEqualTo(401);
        assertThat(CALLS).isEmpty();
    }

    @Test
    void aSummarySendsTheFiguresAndKeepsNamesAndPlacesBack() throws Exception {
        Fleet fleet = fleetWithADriver("AI summary");
        switchOn(fleet.tenant());
        String token = fleet.tenant().adminToken();

        JsonNode insight = body(perform(post("/api/v1/reports/insights"), token, period()));
        assertThat(insight.get("cached").asBoolean()).isFalse();
        assertThat(insight.get("model").asText()).isEqualTo("claude-opus-5-5");
        // The provider wrote about "Driver 1"; the name is put back here. A label that stands for nobody is left alone.
        assertThat(insight.get("answer").asText()).isEqualTo("Tendai Moyo drove the most. Driver 12 is nobody.");

        assertThat(CALLS).hasSize(1);
        Call call = CALLS.get(0);
        assertThat(call.path()).isEqualTo("/v1/messages");
        assertThat(call.apiKey()).isEqualTo("test-key-not-real");
        assertThat(call.beta()).contains("server-side-fallback-2026-07-01");
        JsonNode sent = json.readTree(call.body());
        assertThat(sent.get("model").asText()).isEqualTo("claude-opus-5-5");
        assertThat(sent.get("output_config").get("effort").asText()).isEqualTo("medium");
        assertThat(sent.get("fallbacks").asText()).isEqualTo("default");
        assertThat(sent.has("thinking")).as("thinking is left to the model").isFalse();
        assertThat(sent.has("temperature")).isFalse();
        assertThat(sent.get("system").toString()).contains("Use only the figures in the report");
        String prompt = sent.get("messages").get(0).get("content").toString();
        assertThat(prompt).contains("Write the summary.");
        // The figures and the vehicle are there ...
        assertThat(prompt).contains(fleet.regNo()).contains("Blue Scania").contains("previousPeriodTotals").contains("Driver 1");
        // ... the driver's name, phone and licence, the tag and every coordinate are not.
        assertThat(call.body()).doesNotContain("Tendai").doesNotContain("Moyo").doesNotContain("263771234567")
                .doesNotContain("LIC-778899").doesNotContain(String.format("%016X", ScenarioGenerator.DRIVER_TAG_B))
                .doesNotContain(fleet.imei()).doesNotContain("test-key-not-real").doesNotContain("\\\"lat").doesNotContain("-17.8").doesNotContain("31.0");

        // The same figures and question again: answered from the database, nothing sent.
        JsonNode again = body(perform(post("/api/v1/reports/insights"), token, period()));
        assertThat(again.get("cached").asBoolean()).isTrue();
        assertThat(again.get("answer").asText()).isEqualTo(insight.get("answer").asText());
        assertThat(CALLS).hasSize(1);
        assertThat(count("SELECT input_tokens FROM report_insight WHERE tenant_id = ?", fleet.tenant().tenantId())).isEqualTo(1200);

        // A question is sent after the report and gets its own answer.
        answer = "Three trips.";
        JsonNode asked = body(perform(post("/api/v1/reports/insights"), token, question("How many trips did the Scania make?")));
        assertThat(asked.get("answer").asText()).isEqualTo("Three trips.");
        assertThat(CALLS).hasSize(2);
        String second = json.readTree(CALLS.get(1).body()).get("messages").get(0).get("content").toString();
        assertThat(second).contains("How many trips did the Scania make?").doesNotContain("Write the summary.");
        assertThat(status(perform(post("/api/v1/reports/insights"), token, question("x".repeat(501))))).isEqualTo(400);
    }

    @Test
    void aClientCanAskOnlySoOftenAndAFailureIsNotStored() throws Exception {
        Fleet fleet = fleetWithADriver("AI limits");
        switchOn(fleet.tenant());
        String token = fleet.tenant().adminToken();

        status = 400;
        assertThat(status(perform(post("/api/v1/reports/insights"), token, question("first")))).isEqualTo(502);
        assertThat(count("SELECT count(*) FROM report_insight WHERE tenant_id = ?", fleet.tenant().tenantId())).isZero();
        status = 200;
        for (String q : new String[]{"first", "second", "third"}) {
            body(perform(post("/api/v1/reports/insights"), token, question(q)));
        }
        int sent = CALLS.size();
        assertThat(status(perform(post("/api/v1/reports/insights"), token, question("fourth")))).as("the limit is three a day").isEqualTo(429);
        assertThat(CALLS).hasSize(sent);
        // Stored answers stay free, and another client has its own allowance.
        assertThat(body(perform(post("/api/v1/reports/insights"), token, question("second"))).get("cached").asBoolean()).isTrue();
        TenantFixture other = newTenant("AI other");
        switchOn(other);
        assertThat(body(perform(post("/api/v1/reports/insights"), other.adminToken(), question("first"))).get("cached").asBoolean()).isFalse();
    }

    @Test
    void labelsAreReplacedWhole() {
        Map<String, String> names = Map.of("Driver 1", "Tendai", "Driver 12", "Farai $1");
        assertThat(ReportInsights.restoreNames("Driver 12 and Driver 1, not Driver 3. Driver 1's day.", names))
                .isEqualTo("Farai $1 and Tendai, not Driver 3. Tendai's day.");
    }
}
