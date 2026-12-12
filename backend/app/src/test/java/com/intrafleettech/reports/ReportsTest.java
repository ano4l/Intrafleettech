package com.intrafleettech.reports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.support.FleetTestSupport;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Reports against the real database (progress.md Phase 8, item 5): the figures a report shows are compared with
 * the trips and events they were added up from, before and after the things that change them.
 */
class ReportsTest extends FleetTestSupport {

    /** The scenario day is yesterday (UTC), which is the same calendar day in Harare; a day either side for slack. */
    private static String period() {
        LocalDate yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        return "from=" + yesterday.minusDays(1) + "&to=" + yesterday.plusDays(2);
    }

    private JsonNode overview(String token) throws Exception {
        return body(perform(get("/api/v1/reports/overview?" + period()), token));
    }

    /** The overview without the moment it was made. */
    private String stable(JsonNode overview) {
        ObjectNode copy = overview.deepCopy();
        copy.remove("generatedAt");
        return copy.toString();
    }

    private Fleet workingFleet(TenantFixture tenant) throws Exception {
        Fleet fleet = fleet(tenant);
        ingest(day(fleet.imei()));
        process(fleet.deviceId());
        return fleet;
    }

    @Test
    void theOverviewEqualsWhatTheTripsAndEventsAddUpTo() throws Exception {
        TenantFixture tenant = newTenant("Reports");
        Fleet first = workingFleet(tenant);
        Fleet second = workingFleet(tenant);
        Fleet parked = fleet(tenant);
        long t = tenant.tenantId();

        JsonNode overview = overview(tenant.adminToken());
        JsonNode totals = overview.get("totals");
        long trips = count("SELECT count(*) FROM trip WHERE tenant_id = ? AND status = 'CLOSED'", t);
        assertThat(trips).as("the day has trips").isGreaterThan(6);
        assertThat(totals.get("trips").asLong()).isEqualTo(trips);
        assertThat(totals.get("distanceM").asLong()).isEqualTo(count("SELECT sum(distance_m) FROM trip WHERE tenant_id = ? AND status = 'CLOSED'", t));
        assertThat(totals.get("durationS").asLong()).isEqualTo(count("""
                SELECT sum(EXTRACT(EPOCH FROM end_time - start_time)::int) FROM trip WHERE tenant_id = ? AND status = 'CLOSED'""", t));
        assertThat(totals.get("idleS").asLong()).isEqualTo(count("SELECT sum(idle_s) FROM trip WHERE tenant_id = ? AND status = 'CLOSED'", t));
        long overspeeds = count("""
                SELECT count(*) FROM event WHERE tenant_id = ? AND type IN ('OVERSPEED', 'DEVICE_OVERSPEED')
                  AND merged_into IS NULL""", t);
        assertThat(overspeeds).as("the day has an overspeed").isPositive();
        assertThat(totals.get("overspeedCount").asLong()).isEqualTo(overspeeds);
        assertThat(totals.get("harshEvents").asLong()).isEqualTo(count("SELECT count(*) FROM event WHERE tenant_id = ? AND type LIKE 'HARSH_%'", t));
        assertThat(totals.get("vehiclesActive").asInt()).isEqualTo(2);
        assertThat(overview.get("vehiclesTotal").asInt()).isEqualTo(3);
        assertThat(overview.get("previous").get("trips").asInt()).as("nothing happened in the days before").isZero();
        assertThat(overview.get("timezone").asText()).isEqualTo("Africa/Harare");

        // Every day of the period is listed; all the driving is on one of them.
        JsonNode days = overview.get("days");
        assertThat(days).hasSize(4);
        long busy = 0;
        for (JsonNode day : days) {
            if (day.get("trips").asLong() > 0) {
                busy++;
                assertThat(day.get("trips").asLong()).isEqualTo(trips);
                assertThat(day.get("vehiclesActive").asInt()).isEqualTo(2);
            }
        }
        assertThat(busy).isEqualTo(1);

        // Every vehicle is listed, the one that never moved included, and the rows add up to the totals.
        JsonNode vehicles = overview.get("vehicles");
        assertThat(vehicles).hasSize(3);
        long sum = 0;
        for (JsonNode vehicle : vehicles) {
            sum += vehicle.get("distanceM").asLong();
            if (vehicle.get("vehicleId").asLong() == parked.vehicleId()) {
                assertThat(vehicle.get("trips").asInt()).isZero();
                assertThat(vehicle.get("daysActive").asInt()).isZero();
            } else {
                assertThat(vehicle.get("vehicleId").asLong()).isIn(first.vehicleId(), second.vehicleId());
                assertThat(vehicle.get("daysActive").asInt()).isEqualTo(1);
                assertThat(vehicle.get("distanceM").asLong()).isEqualTo(count(
                        "SELECT sum(distance_m) FROM trip WHERE vehicle_id = ? AND status = 'CLOSED'", vehicle.get("vehicleId").asLong()));
            }
        }
        assertThat(sum).isEqualTo(totals.get("distanceM").asLong());
        assertThat(overview.get("worstOverspeeds")).isNotEmpty();
        assertThat(overview.get("worstOverspeeds").get(0).get("maxSpeedKmh").asDouble())
                .isGreaterThan(overview.get("worstOverspeeds").get(0).get("limitKmh").asDouble());

        // Nothing is left to add up, and reading again adds nothing up.
        assertThat(count("SELECT count(*) FROM report_dirty WHERE tenant_id = ?", t)).isZero();
        assertThat(stable(overview(tenant.adminToken()))).isEqualTo(stable(overview));
    }

    @Test
    void givingATagItsDriverMovesTheDrivingToTheDriver() throws Exception {
        TenantFixture tenant = newTenant("Report drivers");
        workingFleet(tenant);
        String token = tenant.adminToken();

        JsonNode before = overview(token).get("drivers");
        assertThat(before).as("all driving is by nobody yet").hasSize(1);
        assertThat(before.get(0).get("driverId").asLong()).isZero();
        assertThat(before.get(0).get("name").isNull()).isTrue();

        // The change is made by the client's own user, through the API role; the report follows.
        long tendai = body(perform(post("/api/v1/drivers"), token, Map.of("name", "Tendai"))).get("id").asLong();
        // The afternoon's trip carries the second driver's tag (the driver changed half-way).
        String tagB = String.format("%016X", com.intrafleettech.simulator.ScenarioGenerator.DRIVER_TAG_B);
        long tagId = 0;
        for (JsonNode tag : body(perform(get("/api/v1/tags?unassigned=true"), token))) {
            if (tag.get("tagId").asText().equals(tagB)) {
                tagId = tag.get("id").asLong();
            }
        }
        body(perform(put("/api/v1/tags/" + tagId + "/driver"), token, Map.of("driverId", tendai)));

        JsonNode after = overview(token);
        JsonNode drivers = after.get("drivers");
        assertThat(drivers).hasSize(2);
        JsonNode named = drivers.get(0).get("driverId").asLong() == tendai ? drivers.get(0) : drivers.get(1);
        assertThat(named.get("name").asText()).isEqualTo("Tendai");
        assertThat(named.get("trips").asLong()).isEqualTo(count("SELECT count(*) FROM trip WHERE driver_id = ? AND status = 'CLOSED'", tendai));
        assertThat(named.get("trips").asLong()).isPositive();
        assertThat(drivers.get(0).get("trips").asLong() + drivers.get(1).get("trips").asLong())
                .isEqualTo(after.get("totals").get("trips").asLong());
    }

    @Test
    void derivingEverythingAgainLeavesTheReportAsItWas() throws Exception {
        TenantFixture tenant = newTenant("Report replay");
        Fleet fleet = workingFleet(tenant);
        String before = stable(overview(tenant.adminToken()));

        processor.request(fleet.deviceId(), null, "test");
        assertThat(process(fleet.deviceId()).rewound()).isTrue();
        assertThat(count("SELECT count(*) FROM report_dirty WHERE tenant_id = ?", tenant.tenantId()))
                .as("the replay marked the day").isPositive();
        assertThat(stable(overview(tenant.adminToken()))).isEqualTo(before);

        // A trip that goes away goes out of the report.
        long trips = count("SELECT count(*) FROM trip WHERE tenant_id = ? AND status = 'CLOSED'", tenant.tenantId());
        systemDb.jdbc().sql("DELETE FROM trip WHERE id = (SELECT min(id) FROM trip WHERE tenant_id = ? AND status = 'CLOSED')")
                .param(1, tenant.tenantId()).update();
        assertThat(overview(tenant.adminToken()).get("totals").get("trips").asLong()).isEqualTo(trips - 1);
    }

    @Test
    void aClientsReportHoldsOnlyItsOwnFleet() throws Exception {
        TenantFixture mine = newTenant("Report A");
        Fleet fleet = workingFleet(mine);
        TenantFixture other = newTenant("Report B");
        fleet(other);

        JsonNode theirs = overview(other.adminToken());
        assertThat(theirs.get("totals").get("trips").asInt()).isZero();
        assertThat(theirs.get("totals").get("distanceM").asLong()).isZero();
        assertThat(theirs.get("vehicles")).hasSize(1);
        assertThat(theirs.get("vehicles").get(0).get("vehicleId").asLong()).isNotEqualTo(fleet.vehicleId());
        assertThat(theirs.get("drivers")).isEmpty();
        assertThat(theirs.get("worstOverspeeds")).isEmpty();
        String csv = perform(get("/api/v1/reports/export?table=trips&" + period()), other.adminToken())
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(csv.lines()).as("header only").hasSize(1);
        assertThat(csv).doesNotContain(fleet.regNo());
        assertThat(status(perform(get("/api/v1/reports/overview"), null))).isEqualTo(401);
        assertThat(overview(newUserToken(mine, "VIEWER")).get("totals").get("trips").asInt()).as("read-only users read reports").isPositive();
    }

    @Test
    void theTablesComeAsCsvFiles() throws Exception {
        TenantFixture tenant = newTenant("Report files");
        // A vehicle name that a spreadsheet would run as a formula.
        Fleet fleet = fleet(tenant, Map.of("name", "=HYPERLINK(\"http://evil.example\",\"x\")"));
        ingest(day(fleet.imei()));
        process(fleet.deviceId());
        String token = tenant.adminToken();
        long trips = count("SELECT count(*) FROM trip WHERE tenant_id = ? AND status = 'CLOSED'", tenant.tenantId());

        MvcResult result = perform(get("/api/v1/reports/export?table=trips&" + period()), token);
        assertThat(status(result)).isEqualTo(200);
        assertThat(result.getResponse().getContentType()).startsWith("text/csv");
        assertThat(result.getResponse().getHeader("Content-Disposition")).contains("attachment").contains("trips-");
        String csv = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(csv.lines().count()).isEqualTo(trips + 1);
        assertThat(csv.lines().findFirst().orElseThrow()).contains("Start,End,Vehicle");
        assertThat(csv).contains(fleet.regNo());
        assertThat(csv).as("the formula is made plain text").contains("\"'=HYPERLINK(").doesNotContain(",=HYPERLINK(");

        String vehicles = perform(get("/api/v1/reports/export?table=vehicles&" + period()), token)
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(vehicles.lines()).hasSize(2);
        assertThat(vehicles).contains(fleet.regNo()).contains("Distance km");
        for (String table : new String[]{"drivers", "days", "sites"}) {
            assertThat(status(perform(get("/api/v1/reports/export?table=" + table + "&" + period()), token))).as(table).isEqualTo(200);
        }
        assertThat(status(perform(get("/api/v1/reports/export?table=secrets&" + period()), token))).isEqualTo(400);
        assertThat(status(perform(get("/api/v1/reports/overview?from=2026-03-10&to=2026-03-01"), token))).isEqualTo(400);
        assertThat(status(perform(get("/api/v1/reports/overview?from=2024-01-01&to=2026-03-01"), token))).as("over a year").isEqualTo(400);
        assertThat(ReportController.cell("-1+1")).isEqualTo("'-1+1");
        assertThat(ReportController.cell("Smith, J \"Jo\"")).isEqualTo("\"Smith, J \"\"Jo\"\"\"");
        assertThat(ReportController.cell(-12.5)).as("a number stays a number").isEqualTo("-12.5");
    }

    private String pdfText(MvcResult result) throws Exception {
        assertThat(status(result)).isEqualTo(200);
        assertThat(result.getResponse().getContentType()).isEqualTo("application/pdf");
        try (PDDocument document = Loader.loadPDF(result.getResponse().getContentAsByteArray())) {
            return new PDFTextStripper().getText(document);
        }
    }

    /** The layout itself is checked in ReportPdfTest; here, that the file holds this client's report and no other's. */
    @Test
    void theWholeReportComesAsAPdf() throws Exception {
        TenantFixture mine = newTenant("Report PDF A");
        Fleet fleet = workingFleet(mine);
        TenantFixture other = newTenant("Report PDF B");
        Fleet theirs = fleet(other);
        String name = systemDb.jdbc().sql("SELECT name FROM tenant WHERE id = ?").param(1, mine.tenantId())
                .query(String.class).single();
        JsonNode totals = overview(mine.adminToken()).get("totals");

        MvcResult result = perform(get("/api/v1/reports/pdf?" + period()), mine.adminToken());
        String text = pdfText(result);
        assertThat(result.getResponse().getHeader("Content-Disposition")).contains("attachment").contains("fleet-report-")
                .endsWith(".pdf\"");
        assertThat(result.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(text).contains(name, fleet.regNo(), "Distance per day", "Page 1 of 1").doesNotContain(theirs.regNo());
        assertThat(text).as("the trips of the overview").containsPattern("TRIPS[\\s\\S]*\\b" + totals.get("trips").asInt() + "\\b");
        assertThat(totals.get("overspeedCount").asInt()).isPositive();
        assertThat(text).doesNotContain("No overspeeding in this period.");

        String quiet = pdfText(perform(get("/api/v1/reports/pdf?" + period()), other.adminToken()));
        assertThat(quiet).contains(theirs.regNo(), "No driving was recorded in this period.").doesNotContain(fleet.regNo());

        assertThat(pdfText(perform(get("/api/v1/reports/pdf"), newUserToken(mine, "VIEWER")))).as("read-only users, default period")
                .contains(fleet.regNo());
        assertThat(status(perform(get("/api/v1/reports/pdf"), null))).isEqualTo(401);
        assertThat(status(perform(get("/api/v1/reports/pdf"), platformToken()))).as("staff have no client").isEqualTo(403);
        assertThat(status(perform(get("/api/v1/reports/pdf?from=2026-03-10&to=2026-03-01"), mine.adminToken()))).isEqualTo(400);
    }

    @Test
    void staffSetTheTimeZoneADayIsCountedIn() throws Exception {
        TenantFixture tenant = newTenant("Report zones");
        workingFleet(tenant);
        String staff = platformToken();
        String path = "/api/v1/platform/tenants/" + tenant.tenantId() + "/reporting";
        JsonNode harare = overview(tenant.adminToken());
        long trips = harare.get("totals").get("trips").asLong();

        assertThat(status(perform(put(path), tenant.adminToken(), Map.of("timezone", "UTC")))).as("staff only").isEqualTo(403);
        assertThat(status(perform(put(path), staff, Map.of("timezone", "Mars/Olympus")))).isEqualTo(400);
        assertThat(body(perform(get(path), staff)).get("aiReports").asBoolean()).isFalse();

        // Fourteen hours ahead of UTC: the afternoon's trips now fall on the next calendar day.
        JsonNode updated = body(perform(put(path), staff, Map.of("timezone", "Pacific/Kiritimati")));
        assertThat(updated.get("timezone").asText()).isEqualTo("Pacific/Kiritimati");
        assertThat(updated.get("aiReports").asBoolean()).isFalse();
        JsonNode line = overview(tenant.adminToken());
        assertThat(line.get("timezone").asText()).isEqualTo("Pacific/Kiritimati");
        assertThat(line.get("totals").get("trips").asLong()).as("the same trips").isEqualTo(trips);
        long busyDays = 0;
        for (JsonNode day : line.get("days")) {
            busyDays += day.get("trips").asLong() > 0 ? 1 : 0;
        }
        assertThat(busyDays).as("now spread over two days").isEqualTo(2);
        assertThat(line.get("totals").get("vehicleDays").asInt()).isEqualTo(2);
    }
}
