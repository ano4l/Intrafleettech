package com.intrafleettech.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.ingest.TraccarForwardController;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** The bench report and record export (P5-2, P5-6): counted from what a tracker really sent. */
class BenchReportTest extends IntegrationTest {

    private void forward(String imei, Instant time, Consumer<ObjectNode> attributes) throws Exception {
        ObjectNode payload = json.createObjectNode();
        ObjectNode position = payload.putObject("position");
        position.put("id", 0);
        position.put("deviceTime", time.toString());
        position.put("serverTime", Instant.now().toString());
        position.put("valid", true);
        position.put("latitude", -17.8292);
        position.put("longitude", 31.0522);
        position.put("altitude", 1490.0);
        position.put("speed", 27.0);
        position.put("course", 90.0);
        ObjectNode values = position.putObject("attributes");
        values.put("sat", 9);
        values.put("priority", 0);
        values.put("event", 0);
        values.put("ignition", true);
        values.put("power", 27.6);
        attributes.accept(values);
        payload.putObject("device").put("uniqueId", imei);
        assertThat(status(mvc.perform(post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload))
                .header(TraccarForwardController.SECRET_HEADER, TestDatabase.INGEST_SECRET)).andReturn())).isEqualTo(200);
    }

    private static JsonNode byKey(JsonNode list, String field, String value) {
        for (JsonNode item : list) {
            if (value.equals(item.get(field).asText())) {
                return item;
            }
        }
        throw new AssertionError("no " + field + " = " + value + " in " + list);
    }

    @Test
    void theReportCountsWhatTheTrackerSent() throws Exception {
        TenantFixture client = newTenant("Bench");
        String staff = platformToken();
        long vehicle = body(perform(post("/api/v1/vehicles"), client.adminToken(), Map.of("regNo", "BN" + unique()))).get("id").asLong();
        String imei = newImei();
        long device = body(perform(post("/api/v1/platform/devices"), staff, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + device + "/activate"), staff));
        body(perform(post("/api/v1/platform/devices/" + device + "/assign"), staff, Map.of("tenantId", client.tenantId(),
                "vehicleId", vehicle, "effectiveFrom", Instant.now().minus(2, ChronoUnit.DAYS).toString())));

        Instant start = Instant.now().minus(3, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        for (int i = 0; i < 5; i++) {
            int n = i;
            forward(imei, start.plusSeconds(10L * i), a -> a.put("odometer", 1000 + 100 * n));
        }
        // An hour of silence, then the tracker is back with a tag in the reader and a reading we have no name for.
        forward(imei, start.plusSeconds(3640), a -> a.put("driverUniqueId", "0123456789abcdef").put("io999", 7));
        forward(imei, start.plusSeconds(3650), a -> a.put("driverUniqueId", "0123456789abcdef"));
        // Overspeed starts: an event record caused by reading 255.
        forward(imei, start.plusSeconds(3660), a -> a.put("event", 255).put("io255", 112));
        // One record from the silent hour arrives after the newer ones: a backlog.
        forward(imei, start.plusSeconds(1800), a -> a.put("odometer", 5000));

        JsonNode report = body(perform(get("/api/v1/platform/devices/" + device + "/bench-report"), staff));
        assertThat(report.get("imei").asText()).isEqualTo(imei);
        JsonNode totals = report.get("totals");
        assertThat(totals.get("records").asInt()).isEqualTo(9);
        assertThat(totals.get("withFix").asInt()).isEqualTo(9);
        assertThat(totals.get("forwarded").asInt()).isEqualTo(9);
        assertThat(totals.get("reconciled").asInt()).isZero();
        assertThat(totals.get("lateRecords").asInt()).isEqualTo(1);
        assertThat(totals.get("perDay").asDouble()).isEqualTo(9.0);
        assertThat(Instant.parse(totals.get("first").asText())).isEqualTo(start);
        assertThat(totals.get("delayMaxS").asDouble()).isBetween(3 * 3600.0 - 5, 3 * 3600.0 + 120);

        int perDay = 0;
        for (JsonNode day : report.get("days")) {
            perDay += day.get("records").asInt();
        }
        assertThat(perDay).isEqualTo(9);

        // The two halves of the silent hour around the late record are the longest stretches without data.
        JsonNode gaps = report.get("gaps");
        assertThat(gaps.get(0).get("seconds").asLong()).isEqualTo(1840);
        assertThat(gaps.get(1).get("seconds").asLong()).isEqualTo(1760);

        JsonNode readings = report.get("readings");
        JsonNode voltage = byKey(readings, "key", "ext_voltage_mv");
        assertThat(voltage.get("records").asInt()).isEqualTo(9);
        assertThat(voltage.get("share").asDouble()).isEqualTo(1.0);
        assertThat(voltage.get("min").asDouble()).isEqualTo(27600);
        assertThat(voltage.get("max").asDouble()).isEqualTo(27600);
        assertThat(voltage.get("known").asBoolean()).isTrue();
        JsonNode odometer = byKey(readings, "key", "odometer_m");
        assertThat(odometer.get("records").asInt()).isEqualTo(6);
        assertThat(odometer.get("min").asDouble()).isEqualTo(1000);
        assertThat(odometer.get("max").asDouble()).isEqualTo(5000);
        assertThat(odometer.get("distinct").asInt()).isEqualTo(6);
        assertThat(odometer.get("last").asText()).isEqualTo("5000");
        assertThat(byKey(readings, "key", "ignition").get("last").asText()).isEqualTo("true");
        JsonNode unnamed = byKey(readings, "key", "io_999");
        assertThat(unnamed.get("known").asBoolean()).isFalse();
        assertThat(unnamed.get("records").asInt()).isEqualTo(1);

        // The tag is on two records out of nine: this tracker sends it while the tag is present, not on every record.
        JsonNode tags = report.get("tags");
        assertThat(tags).hasSize(1);
        assertThat(tags.get(0).get("records").asInt()).isEqualTo(2);
        assertThat(tags.get(0).get("value").asText()).hasSize(16);

        JsonNode events = report.get("events");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("eventIoId").asInt()).isEqualTo(255);
        assertThat(events.get(0).get("key").asText()).isEqualTo("overspeed_kmh");
        assertThat(events.get(0).get("values").get(0).asText()).isEqualTo("112");

        assertThat(report.get("storage").get("avgRecordBytes").asDouble()).isBetween(50.0, 2000.0);

        // A period before the tracker sent anything is empty, not an error.
        JsonNode empty = body(perform(get("/api/v1/platform/devices/" + device + "/bench-report?from="
                + start.minus(5, ChronoUnit.DAYS) + "&to=" + start.minus(4, ChronoUnit.DAYS)), staff));
        assertThat(empty.get("totals").get("records").asInt()).isZero();
        assertThat(empty.get("readings")).isEmpty();
        assertThat(empty.get("totals").get("first").isNull()).isTrue();

        // The records themselves, oldest first, with every reading under its name.
        JsonNode records = body(perform(get("/api/v1/platform/devices/" + device + "/records"), staff));
        assertThat(records).hasSize(9);
        assertThat(Instant.parse(records.get(0).get("deviceTime").asText())).isEqualTo(start);
        assertThat(Instant.parse(records.get(5).get("deviceTime").asText())).isEqualTo(start.plusSeconds(1800));
        assertThat(records.get(0).get("readings").get("ignition").asBoolean()).isTrue();
        assertThat(records.get(0).get("readings").get("ext_voltage_mv").asInt()).isEqualTo(27600);
        assertThat(records.get(8).get("eventIoId").asInt()).isEqualTo(255);
        assertThat(records.get(8).get("readings").get("overspeed_kmh").asInt()).isEqualTo(112);
        assertThat(records.get(0).get("speedKmh").asDouble()).isEqualTo(50.0);
        assertThat(body(perform(get("/api/v1/platform/devices/" + device + "/records?limit=3"), staff))).hasSize(3);

        // Staff only, and the period is bounded.
        for (String path : new String[]{"/bench-report", "/records"}) {
            assertThat(status(perform(get("/api/v1/platform/devices/" + device + path), client.adminToken()))).isEqualTo(403);
            assertThat(status(perform(get("/api/v1/platform/devices/999999999" + path), staff))).isEqualTo(404);
            assertThat(status(perform(get("/api/v1/platform/devices/" + device + path + "?from=2026-01-01T00:00:00Z&to=2026-06-01T00:00:00Z"), staff))).isEqualTo(400);
            assertThat(status(perform(get("/api/v1/platform/devices/" + device + path + "?from=" + start + "&to=" + start), staff))).isEqualTo(400);
        }
    }
}
