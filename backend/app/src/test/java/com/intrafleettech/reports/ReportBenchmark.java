package com.intrafleettech.reports;

import com.fasterxml.jackson.databind.JsonNode;
import com.intrafleettech.support.IntegrationTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * How fast reports are with a year of history for a fleet ten times the pilot: 200 vehicles, 6 trips and 2 events
 * each a day for 365 days (438,000 trips, 146,000 events). Measures adding the year up, reading the overview for
 * 30, 90 and 365 days through the web layer, the same figures computed straight from the trips and events (what a
 * report without the daily rollup would have to do), a report after one more trip, and the trips file.
 *
 * <p>Not part of normal builds. Run:
 * mvn verify -pl app -am -Dgroups=soak -Dift.test.excluded=none -Dtest=ReportBenchmark -Dsurefire.failIfNoSpecifiedTests=false
 */
@Tag("soak")
class ReportBenchmark extends IntegrationTest {

    private static final int VEHICLES = 200;
    private static final int DAYS = 365;
    private static final int TRIPS_A_DAY = 6;

    @Autowired
    private ReportRollup rollup;

    private static double ms(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }

    private interface Work {
        void run() throws Exception;
    }

    /** The median of five runs, in milliseconds. */
    private static double median(Work work) throws Exception {
        long[] runs = new long[5];
        for (int i = 0; i < runs.length; i++) {
            long started = System.nanoTime();
            work.run();
            runs[i] = System.nanoTime() - started;
        }
        Arrays.sort(runs);
        return ms(runs[2]);
    }

    @Test
    void aYearOfATwoHundredVehicleFleet() throws Exception {
        TenantFixture tenant = newTenant("Report bench");
        long t = tenant.tenantId();
        String token = tenant.adminToken();
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Harare"));
        LocalDate first = today.minusDays(DAYS - 1);

        systemDb.jdbc().sql("INSERT INTO vehicle (tenant_id, reg_no) SELECT ?, 'RB' || n FROM generate_series(1, ?) n")
                .param(1, t).param(2, VEHICLES).update();
        systemDb.jdbc().sql("INSERT INTO driver (tenant_id, name) SELECT ?, 'Driver ' || chr(64 + n) FROM generate_series(1, 20) n")
                .param(1, t).update();
        long imeiBase = 860_000_000_000_000L + (System.nanoTime() % 1_000_000_000L) * 1_000;
        systemDb.jdbc().sql("""
                INSERT INTO device (imei, model, tenant_id, vehicle_id, status)
                SELECT (? + row_number() OVER (ORDER BY id))::text, 'FMC150', tenant_id, id, 'ACTIVE' FROM vehicle WHERE tenant_id = ?""")
                .param(1, imeiBase).param(2, t).update();

        // One trip every two hours from 05:00 local, 50 minutes each. A vehicle has one driver a day, another the
        // next; one trip in ten is driven without a tag.
        long started = System.nanoTime();
        int trips = systemDb.jdbc().sql("""
                INSERT INTO trip (tenant_id, vehicle_id, device_id, driver_id, start_time, end_time, distance_m,
                    distance_source, max_speed_kmh, idle_s, status, generation)
                SELECT d.tenant_id, d.vehicle_id, d.id,
                       CASE WHEN (d.id + k + day) % 10 = 0 THEN NULL ELSE dr.ids[1 + (d.id + day) % 20] END,
                       ts, ts + interval '50 minutes', 20000 + ((d.id * 31 + day * 17 + k * 7) % 40000), 'GPS',
                       60 + ((d.id + day + k) % 50), 120 + ((d.id + day * 3 + k) % 600), 'CLOSED', 1
                FROM device d
                CROSS JOIN generate_series(0, ? - 1) day
                CROSS JOIN generate_series(0, ? - 1) k
                CROSS JOIN LATERAL (SELECT ((CAST(? AS date) + day)::timestamp + interval '5 hours' + k * interval '2 hours')
                                               AT TIME ZONE 'Africa/Harare' AS ts) x
                CROSS JOIN (SELECT array_agg(id ORDER BY id) AS ids FROM driver WHERE tenant_id = ?) dr
                WHERE d.tenant_id = ?
                ORDER BY day, d.id, k""")
                .param(1, DAYS).param(2, TRIPS_A_DAY).param(3, first).param(4, t).param(5, t).update();
        int events = systemDb.jdbc().sql("""
                INSERT INTO event (tenant_id, vehicle_id, device_id, driver_id, type, start_time, end_time, payload, generation)
                SELECT tr.tenant_id, tr.vehicle_id, tr.device_id, tr.driver_id,
                       CASE WHEN EXTRACT(HOUR FROM tr.start_time AT TIME ZONE 'Africa/Harare') = 5 THEN 'OVERSPEED' ELSE 'HARSH_BRAKING' END,
                       tr.start_time + interval '10 minutes', tr.start_time + interval '12 minutes',
                       jsonb_build_object('maxSpeedKmh', 90 + (tr.id % 40), 'limitKmh', 80, 'durationS', 120), 1
                FROM trip tr
                WHERE tr.tenant_id = ? AND EXTRACT(HOUR FROM tr.start_time AT TIME ZONE 'Africa/Harare') IN (5, 9)""")
                .param(1, t).update();
        double seedS = (System.nanoTime() - started) / 1e9;
        assertThat(trips).isEqualTo(VEHICLES * DAYS * TRIPS_A_DAY);
        long marks = systemDb.jdbc().sql("SELECT count(*) FROM report_dirty WHERE tenant_id = ?").param(1, t).query(Long.class).single();
        systemDb.jdbc().sql("ANALYZE trip").update();
        systemDb.jdbc().sql("ANALYZE event").update();

        // 1. The whole year added up from nothing (what a time zone change or the first start after upgrading costs).
        started = System.nanoTime();
        int daysDone = rollup.refresh(t, first.minusDays(1), today.plusDays(1));
        double rebuildS = (System.nanoTime() - started) / 1e9;
        long rows = systemDb.jdbc().sql("SELECT count(*) FROM report_vehicle_day WHERE tenant_id = ?").param(1, t).query(Long.class).single();
        long driverRows = systemDb.jdbc().sql("SELECT count(*) FROM report_driver_day WHERE tenant_id = ?").param(1, t).query(Long.class).single();
        assertThat(systemDb.jdbc().sql("SELECT count(*) FROM report_dirty WHERE tenant_id = ?").param(1, t).query(Long.class).single()).isZero();
        systemDb.jdbc().sql("ANALYZE report_vehicle_day").update();
        systemDb.jdbc().sql("ANALYZE report_driver_day").update();

        // 2. The overview through the web layer, with sign-in, tenant scope and JSON.
        JsonNode year = body(perform(get("/api/v1/reports/overview?from=" + first + "&to=" + today), token));
        assertThat(year.get("totals").get("trips").asLong()).isEqualTo(trips);
        assertThat(year.get("totals").get("overspeedCount").asLong() + year.get("totals").get("harshEvents").asLong()).isEqualTo(events);
        assertThat(year.get("vehicles")).hasSize(VEHICLES);
        double[] overview = new double[3];
        double[] direct = new double[3];
        int[] spans = {30, 90, 365};
        for (int i = 0; i < spans.length; i++) {
            LocalDate from = today.minusDays(spans[i] - 1);
            String url = "/api/v1/reports/overview?from=" + from + "&to=" + today;
            overview[i] = median(() -> body(perform(get(url), token)));
            // The least a report without the rollup would do: the same figures by vehicle, driver and day from the rows.
            direct[i] = median(() -> systemDb.jdbc().sql("""
                    SELECT count(*) FROM (
                        SELECT vehicle_id, COALESCE(driver_id, 0), (start_time AT TIME ZONE 'Africa/Harare')::date, count(*),
                               sum(distance_m), sum(EXTRACT(EPOCH FROM end_time - start_time))::int, sum(idle_s), max(max_speed_kmh)
                        FROM trip
                        WHERE tenant_id = ? AND status = 'CLOSED'
                          AND start_time >= (CAST(? AS date)::timestamp AT TIME ZONE 'Africa/Harare')
                        GROUP BY 1, 2, 3) a
                    CROSS JOIN (
                        SELECT count(*) FROM (
                            SELECT vehicle_id, COALESCE(driver_id, 0), (start_time AT TIME ZONE 'Africa/Harare')::date, type, count(*),
                                   max((payload->>'maxSpeedKmh')::real)
                            FROM event
                            WHERE tenant_id = ? AND merged_into IS NULL
                              AND start_time >= (CAST(? AS date)::timestamp AT TIME ZONE 'Africa/Harare')
                            GROUP BY 1, 2, 3, 4) e) b""")
                    .param(1, t).param(2, from).param(3, t).param(4, from).query(Long.class).single());
        }

        // What one statement costs on this machine before it does any work: a report is about a dozen of them.
        double roundTrip = median(() -> {
            for (int i = 0; i < 20; i++) {
                systemDb.jdbc().sql("SELECT 1").query(Integer.class).single();
            }
        }) / 20;
        System.out.printf("REPORT-BENCH one empty statement to the database and back: %.2f ms%n", roundTrip);
        double idleRefresh = median(() -> rollup.refresh(t, today.minusDays(59), today));
        System.out.printf("REPORT-BENCH checking that 60 days are up to date (nothing to do): %.2f ms%n", idleRefresh);

        // 3. One more trip today, then the 30-day report: the day is added up again before the report is read.
        long device = systemDb.jdbc().sql("SELECT min(id) FROM device WHERE tenant_id = ?").param(1, t).query(Long.class).single();
        String month = "/api/v1/reports/overview?from=" + today.minusDays(29) + "&to=" + today;
        long[] afterChange = new long[5];
        for (int i = 0; i < afterChange.length; i++) {
            systemDb.jdbc().sql("""
                    INSERT INTO trip (tenant_id, vehicle_id, device_id, start_time, end_time, distance_m, distance_source,
                        max_speed_kmh, idle_s, status, generation)
                    SELECT tenant_id, vehicle_id, id, now() - make_interval(mins => ?), now() - make_interval(mins => ?), 1000, 'GPS', 50, 0,
                           'CLOSED', 2 FROM device WHERE id = ?""").param(1, 9 - i).param(2, 8 - i).param(3, device).update();
            long begun = System.nanoTime();
            JsonNode again = body(perform(get(month), token));
            afterChange[i] = System.nanoTime() - begun;
            assertThat(again.get("totals").get("trips").asLong()).isEqualTo(30L * VEHICLES * TRIPS_A_DAY + i + 1);
        }
        Arrays.sort(afterChange);

        // 4. The trips of 30 days as a file (36,000 lines).
        long begun = System.nanoTime();
        String csv = perform(get("/api/v1/reports/export?table=trips&from=" + today.minusDays(29) + "&to=" + today), token)
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        double csvMs = ms(System.nanoTime() - begun);
        long lines = csv.lines().count();

        System.out.printf("""
                        REPORT-BENCH fleet: %d vehicles x %d days: %,d trips, %,d events (seeded in %.1f s, %,d marks written by the triggers)
                        REPORT-BENCH year added up from nothing: %d days in %.2f s (%.1f ms a day), %,d vehicle-day and %,d driver-day rows
                        REPORT-BENCH overview  30 days: %.1f ms   | straight from trips and events: %.1f ms
                        REPORT-BENCH overview  90 days: %.1f ms   | straight from trips and events: %.1f ms
                        REPORT-BENCH overview 365 days: %.1f ms   | straight from trips and events: %.1f ms
                        REPORT-BENCH overview 30 days right after a new trip (today added up again): %.1f ms
                        REPORT-BENCH trips file, 30 days: %,d lines, %.1f MB in %.0f ms
                        """,
                VEHICLES, DAYS, trips, events, seedS, marks, daysDone, rebuildS, rebuildS * 1000 / Math.max(1, daysDone), rows, driverRows,
                overview[0], direct[0], overview[1], direct[1], overview[2], direct[2], ms(afterChange[2]), lines,
                csv.length() / 1_048_576.0, csvMs);
    }
}
