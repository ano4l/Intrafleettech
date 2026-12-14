package com.intrafleettech.reports;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.geofence.Places;
import com.intrafleettech.tenancy.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the current client's reports (progress.md Phase 8, item 5).
 *
 * <p>Totals, the per-day series and the per-vehicle and per-driver tables all come from {@code report_vehicle_day} and {@code report_driver_day} in one
 * pass over the period's rows (a year of a 20-truck fleet is a few thousand rows). Only two things are read from
 * the detailed tables, each through an index on the client and the time: the worst overspeeds and site visits.
 * Distances are metres and times are seconds, as everywhere in the API.
 */
@Service
@Transactional(readOnly = true)
public class Reports {

    public static final int MAX_DAYS = 366;
    private static final int WORST_OVERSPEEDS = 10;

    /** Whole days in the client's time zone, both ends included. */
    public record Period(LocalDate from, LocalDate to, ZoneId zone) {

        public int days() {
            return (int) ChronoUnit.DAYS.between(from, to) + 1;
        }

        /** The same number of days immediately before. */
        public Period previous() {
            return new Period(from.minusDays(days()), from.minusDays(1), zone);
        }

        public Instant start() {
            return from.atStartOfDay(zone).toInstant();
        }

        /** The first moment after the period. */
        public Instant end() {
            return to.plusDays(1).atStartOfDay(zone).toInstant();
        }
    }

    /**
     * @param vehiclesActive vehicles with at least one trip
     * @param vehicleDays    days on which a vehicle made at least one trip, added up over the vehicles
     * @param durationS      ignition-on time of the trips, idling included
     */
    public record Totals(int vehiclesActive, int vehicleDays, int trips, long distanceM, long durationS, long idleS,
                         double maxSpeedKmh, int overspeedCount, long overspeedS, int harshEvents) {
    }

    public record Day(LocalDate day, int vehiclesActive, int trips, long distanceM, long durationS, long idleS,
                      int overspeedCount, int harshEvents) {
    }

    /** @param daysActive days with at least one trip; a vehicle with none in the period is listed with zeros */
    public record VehicleRow(long vehicleId, String regNo, String name, boolean archived, int daysActive, int trips,
                             long distanceM, long durationS, long idleS, double maxSpeedKmh, int overspeedCount,
                             long overspeedS, int harshAcceleration, int harshBraking, int harshCornering,
                             OffsetDateTime lastTripEnd) {
    }

    /**
     * @param driverId        0 for driving with no driver identified
     * @param eventsPer100Km  overspeeds and harsh events per 100 km driven; null under 10 km
     */
    public record DriverRow(long driverId, String name, int daysActive, int trips, long distanceM, long durationS,
                            long idleS, double maxSpeedKmh, int overspeedCount, long overspeedS, int harshAcceleration,
                            int harshBraking, int harshCornering, Double eventsPer100Km) {
    }

    /** @param dwellS time spent at the site by visits that began in the period, up to now for vehicles still there */
    public record SiteRow(long geofenceId, String name, String category, int visits, int vehicles, long dwellS) {
    }

    public record Overspeed(long eventId, long vehicleId, String regNo, String driverName, OffsetDateTime startTime,
                            int durationS, double maxSpeedKmh, int limitKmh, String place) {
    }

    /**
     * Everything a report page shows, in one answer.
     *
     * @param previous the same totals for the period of equal length just before
     */
    public record Overview(LocalDate from, LocalDate to, String timezone, OffsetDateTime generatedAt, int vehiclesTotal,
                           Totals totals, Totals previous, List<Day> days, List<VehicleRow> vehicles,
                           List<DriverRow> drivers, List<SiteRow> sites, List<Overspeed> worstOverspeeds) {
    }

    /** No row is counted twice in these: a row is one vehicle (or driver) on one day. */
    private static final String SUMS = """
            count(*) FILTER (WHERE r.trips > 0) AS active,
            COALESCE(sum(r.trips), 0) AS trips, COALESCE(sum(r.distance_m), 0) AS distance_m,
            COALESCE(sum(r.duration_s), 0) AS duration_s, COALESCE(sum(r.idle_s), 0) AS idle_s,
            COALESCE(max(r.max_speed_kmh), 0) AS max_speed_kmh,
            COALESCE(sum(r.overspeed_count), 0) AS overspeed_count, COALESCE(sum(r.overspeed_s), 0) AS overspeed_s,
            COALESCE(sum(r.harsh_acceleration), 0) AS harsh_acceleration,
            COALESCE(sum(r.harsh_braking), 0) AS harsh_braking,
            COALESCE(sum(r.harsh_cornering), 0) AS harsh_cornering,
            max(r.last_end) AS last_end""";

    /**
     * One group of rollup rows.
     *
     * @param active by day: vehicles with a trip that day; by vehicle or driver: days with a trip
     */
    private record Sum(LocalDate day, Long key, int active, int trips, long distanceM, long durationS, long idleS,
                       double maxSpeedKmh, int overspeedCount, long overspeedS, int harshAcceleration, int harshBraking,
                       int harshCornering, OffsetDateTime lastEnd) {

        static Sum of(ResultSet rs) throws SQLException {
            return new Sum(rs.getObject("day", LocalDate.class), (Long) rs.getObject("k"),
                    rs.getInt("active"), rs.getInt("trips"), rs.getLong("distance_m"), rs.getLong("duration_s"),
                    rs.getLong("idle_s"), rs.getDouble("max_speed_kmh"), rs.getInt("overspeed_count"),
                    rs.getLong("overspeed_s"), rs.getInt("harsh_acceleration"), rs.getInt("harsh_braking"),
                    rs.getInt("harsh_cornering"), rs.getObject("last_end", OffsetDateTime.class));
        }

        int harsh() {
            return harshAcceleration + harshBraking + harshCornering;
        }

        /** The totals of a period from its per-vehicle groups: at most one group per vehicle of the fleet. */
        static Totals totals(Iterable<Sum> byVehicle) {
            int vehicles = 0;
            int vehicleDays = 0;
            int trips = 0;
            long distance = 0;
            long duration = 0;
            long idle = 0;
            double maxSpeed = 0;
            int overspeeds = 0;
            long overspeedS = 0;
            int harsh = 0;
            for (Sum sum : byVehicle) {
                vehicles += sum.active() > 0 ? 1 : 0;
                vehicleDays += sum.active();
                trips += sum.trips();
                distance += sum.distanceM();
                duration += sum.durationS();
                idle += sum.idleS();
                maxSpeed = Math.max(maxSpeed, sum.maxSpeedKmh());
                overspeeds += sum.overspeedCount();
                overspeedS += sum.overspeedS();
                harsh += sum.harsh();
            }
            return new Totals(vehicles, vehicleDays, trips, distance, duration, idle, round1(maxSpeed), overspeeds,
                    overspeedS, harsh);
        }
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Reports.class);

    private final TenantDb db;
    private final Places places;

    public Reports(TenantDb db, Places places) {
        this.db = db;
        this.places = places;
    }

    /** The period asked for, in the client's time zone. Defaults to the 30 days up to today. */
    public Period period(LocalDate from, LocalDate to) {
        ZoneId zone = zone();
        LocalDate last = to == null ? LocalDate.now(zone) : to;
        LocalDate first = from == null ? last.minusDays(29) : from;
        if (first.isAfter(last)) {
            throw ApiException.badRequest("from must not be after to");
        }
        Period period = new Period(first, last, zone);
        if (period.days() > MAX_DAYS) {
            throw ApiException.badRequest("A report covers at most " + MAX_DAYS + " days");
        }
        return period;
    }

    /** The client's own name, as staff entered it. */
    public String clientName() {
        return db.jdbc().sql("SELECT name FROM tenant WHERE id = :t")
                .param("t", TenantContext.requireTenantId()).query(String.class).optional().orElse("");
    }

    public ZoneId zone() {
        String name = db.jdbc().sql("SELECT timezone FROM tenant WHERE id = :t")
                .param("t", TenantContext.requireTenantId()).query(String.class).optional().orElse("UTC");
        try {
            return ZoneId.of(name);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }

    public Overview overview(Period period) {
        long tenant = TenantContext.requireTenantId();
        long t0 = System.nanoTime();

        // ---- one statement, four groupings: the period by day and by vehicle (one pass over its vehicle-days), the
        //      period before by vehicle, and the period by driver. The totals are the per-vehicle rows added up here.
        Map<LocalDate, Sum> byDay = new HashMap<>();
        Map<Long, Sum> byVehicle = new HashMap<>();
        List<Sum> previous = new ArrayList<>();
        List<Sum> byDriver = new ArrayList<>();
        Period before = period.previous();
        db.jdbc().sql("SELECT CASE WHEN GROUPING(r.day) = 0 THEN 'D' ELSE 'V' END AS part, r.day, r.vehicle_id AS k, " + SUMS + """
                         FROM report_vehicle_day r
                        WHERE r.tenant_id = :t AND r.day BETWEEN :from AND :to
                        GROUP BY GROUPING SETS ((r.day), (r.vehicle_id))
                        UNION ALL
                        SELECT 'P', NULL::date, r.vehicle_id, """ + SUMS + """
                         FROM report_vehicle_day r
                        WHERE r.tenant_id = :t AND r.day BETWEEN :beforeFrom AND :beforeTo GROUP BY r.vehicle_id
                        UNION ALL
                        SELECT 'R', NULL::date, r.driver_id, """ + SUMS + """
                         FROM report_driver_day r
                        WHERE r.tenant_id = :t AND r.day BETWEEN :from AND :to GROUP BY r.driver_id""")
                .param("t", tenant).param("from", period.from()).param("to", period.to())
                .param("beforeFrom", before.from()).param("beforeTo", before.to())
                .query((rs, n) -> {
                    Sum sum = Sum.of(rs);
                    switch (rs.getString("part")) {
                        case "D" -> byDay.put(sum.day(), sum);
                        case "V" -> byVehicle.put(sum.key(), sum);
                        case "P" -> previous.add(sum);
                        default -> byDriver.add(sum);
                    }
                    return 0;
                }).list();

        long t1 = System.nanoTime();

        // ---- every day of the period, also the ones on which nothing moved
        List<Day> days = new ArrayList<>();
        for (LocalDate day = period.from(); !day.isAfter(period.to()); day = day.plusDays(1)) {
            Sum sum = byDay.get(day);
            days.add(sum == null ? new Day(day, 0, 0, 0, 0, 0, 0, 0)
                    : new Day(day, sum.active(), sum.trips(), sum.distanceM(), sum.durationS(), sum.idleS(),
                    sum.overspeedCount(), sum.harsh()));
        }

        // ---- every vehicle, also the ones that did not move: an idle vehicle is a finding
        record Named(long id, String regNo, String name, boolean archived) {
        }
        List<Named> registry = db.jdbc().sql("""
                        SELECT id, reg_no, name, (archived_at IS NOT NULL) AS archived FROM vehicle WHERE tenant_id = :t""")
                .param("t", tenant)
                .query((rs, n) -> new Named(rs.getLong("id"), rs.getString("reg_no"), rs.getString("name"), rs.getBoolean("archived")))
                .list();
        List<VehicleRow> vehicles = new ArrayList<>();
        int vehiclesTotal = 0;
        for (Named vehicle : registry) {
            Sum sum = byVehicle.get(vehicle.id());
            if (!vehicle.archived()) {
                vehiclesTotal++;
            }
            if (sum == null) {
                if (!vehicle.archived()) {
                    vehicles.add(new VehicleRow(vehicle.id(), vehicle.regNo(), vehicle.name(), false, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                            0, 0, null));
                }
                continue;
            }
            vehicles.add(new VehicleRow(vehicle.id(), vehicle.regNo(), vehicle.name(), vehicle.archived(), sum.active(),
                    sum.trips(), sum.distanceM(), sum.durationS(), sum.idleS(), round1(sum.maxSpeedKmh()),
                    sum.overspeedCount(), sum.overspeedS(), sum.harshAcceleration(), sum.harshBraking(),
                    sum.harshCornering(), sum.lastEnd()));
        }
        vehicles.sort(Comparator.comparingLong(VehicleRow::distanceM).reversed().thenComparing(VehicleRow::regNo));

        Map<Long, String> driverNames = new HashMap<>();
        db.jdbc().sql("SELECT id, name FROM driver WHERE tenant_id = :t").param("t", tenant)
                .query((rs, n) -> driverNames.put(rs.getLong("id"), rs.getString("name"))).list();
        List<DriverRow> drivers = new ArrayList<>();
        for (Sum sum : byDriver) {
            int events = sum.overspeedCount() + sum.harsh();
            drivers.add(new DriverRow(sum.key(),
                    sum.key() == 0 ? null : driverNames.getOrDefault(sum.key(), "Driver " + sum.key()),
                    sum.active(), sum.trips(), sum.distanceM(), sum.durationS(), sum.idleS(), round1(sum.maxSpeedKmh()),
                    sum.overspeedCount(), sum.overspeedS(), sum.harshAcceleration(), sum.harshBraking(),
                    sum.harshCornering(),
                    sum.distanceM() < 10_000 ? null : (Double) round1(events * 100_000.0 / sum.distanceM())));
        }
        drivers.sort(Comparator.comparingLong(DriverRow::distanceM).reversed().thenComparingLong(DriverRow::driverId));

        long t2 = System.nanoTime();
        List<SiteRow> sites = sites(tenant, period);
        long t3 = System.nanoTime();
        List<Overspeed> worst = worstOverspeeds(tenant, period);
        if (log.isDebugEnabled()) {
            log.debug("overview of {} days: sums {} ms, names {} ms, sites {} ms, worst overspeeds {} ms", period.days(),
                    (t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, (t3 - t2) / 1_000_000, (System.nanoTime() - t3) / 1_000_000);
        }
        return new Overview(period.from(), period.to(), period.zone().getId(), OffsetDateTime.now(ZoneOffset.UTC),
                vehiclesTotal, Sum.totals(byVehicle.values()), Sum.totals(previous), days, vehicles, drivers, sites, worst);
    }

    private List<SiteRow> sites(long tenant, Period period) {
        return db.jdbc().sql("""
                        SELECT g.id AS geofence_id, g.name, g.category, count(*) AS visits,
                               count(DISTINCT gv.vehicle_id) AS vehicles,
                               COALESCE(sum(GREATEST(0, EXTRACT(EPOCH FROM
                                   COALESCE(gv.exit_time, GREATEST(gv.enter_time, now())) - gv.enter_time))), 0)::bigint AS dwell_s
                        FROM geofence_visit gv
                        JOIN geofence g ON g.tenant_id = gv.tenant_id AND g.id = gv.geofence_id
                        WHERE gv.tenant_id = :t AND gv.enter_time >= :lo AND gv.enter_time < :hi
                        GROUP BY g.id, g.name, g.category
                        ORDER BY visits DESC, g.name""")
                .param("t", tenant).param("lo", period.start().atOffset(ZoneOffset.UTC))
                .param("hi", period.end().atOffset(ZoneOffset.UTC))
                .query(SiteRow.class).list();
    }

    private List<Overspeed> worstOverspeeds(long tenant, Period period) {
        record Row(long id, long vehicleId, String regNo, String driverName, OffsetDateTime start, Double lat, Double lon,
                   int durationS, double maxSpeed, int limit) {
        }
        // The worst episodes lie on the vehicle-days whose worst episode is among the worst: those few days are
        // found in the rollup and only their events are read, however long the period is. Equal excesses are
        // told apart by the later day.
        List<Row> rows = db.jdbc().sql("""
                        WITH cells AS (
                            SELECT r.day, r.vehicle_id FROM report_vehicle_day r
                            WHERE r.tenant_id = :t AND r.day BETWEEN :from AND :to AND r.overspeed_worst_over IS NOT NULL
                            ORDER BY r.overspeed_worst_over DESC, r.day DESC, r.vehicle_id LIMIT :n)
                        SELECT e.id, e.vehicle_id, v.reg_no, d.name AS driver_name, e.start_time, e.lat, e.lon,
                               x.duration_s, x.max_speed, x.limit_kmh
                        FROM cells c
                        CROSS JOIN (SELECT timezone FROM tenant WHERE id = :t) z
                        JOIN event e ON e.tenant_id = :t AND e.vehicle_id = c.vehicle_id AND e.type = 'OVERSPEED'
                            AND e.start_time >= (c.day::timestamp AT TIME ZONE z.timezone)
                            AND e.start_time < ((c.day + 1)::timestamp AT TIME ZONE z.timezone)
                        JOIN vehicle v ON v.tenant_id = e.tenant_id AND v.id = e.vehicle_id
                        LEFT JOIN driver d ON d.tenant_id = e.tenant_id AND d.id = e.driver_id
                        CROSS JOIN LATERAL (SELECT
                            CASE WHEN jsonb_typeof(e.payload->'durationS') = 'number' THEN (e.payload->>'durationS')::numeric::int ELSE 0 END AS duration_s,
                            CASE WHEN jsonb_typeof(e.payload->'maxSpeedKmh') = 'number' THEN (e.payload->>'maxSpeedKmh')::real ELSE 0 END AS max_speed,
                            CASE WHEN jsonb_typeof(e.payload->'limitKmh') = 'number' THEN (e.payload->>'limitKmh')::numeric::int ELSE 0 END AS limit_kmh) x
                        ORDER BY (x.max_speed - x.limit_kmh) DESC, e.start_time DESC LIMIT :n""")
                .param("t", tenant).param("from", period.from()).param("to", period.to()).param("n", WORST_OVERSPEEDS)
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getLong("vehicle_id"), rs.getString("reg_no"),
                        rs.getString("driver_name"), rs.getObject("start_time", OffsetDateTime.class),
                        (Double) rs.getObject("lat"), (Double) rs.getObject("lon"), rs.getInt("duration_s"),
                        rs.getDouble("max_speed"), rs.getInt("limit_kmh")))
                .list();
        if (rows.isEmpty()) {
            return List.of();
        }
        Places.Resolver sites = places.current();
        return rows.stream().map(row -> new Overspeed(row.id(), row.vehicleId(), row.regNo(), row.driverName(), row.start(),
                row.durationS(), round1(row.maxSpeed()), row.limit(), sites.at(row.lat(), row.lon()))).toList();
    }

    // ------------------------------------------------------------------------------------------- trip export

    /** One trip as a line of the export. */
    public record TripLine(long id, OffsetDateTime startTime, OffsetDateTime endTime, String regNo, String vehicleName,
                           String driverName, String driverTag, int distanceM, String distanceSource,
                           double maxSpeedKmh, int idleS, Double startLat, Double startLon, Double endLat, Double endLon,
                           String startPlace, String endPlace) {
    }

    /**
     * Closed trips of the period after (afterTime, afterId), oldest first: the export reads them a page at a time
     * and never holds more than one page.
     */
    public List<TripLine> tripPage(Period period, Long vehicleId, Instant afterTime, long afterId, int size,
                                   Places.Resolver sites) {
        StringBuilder sql = new StringBuilder("""
                SELECT t.id, t.start_time, t.end_time, v.reg_no, v.name AS vehicle_name, d.name AS driver_name,
                       t.driver_tag, t.distance_m, t.distance_source, t.max_speed_kmh, t.idle_s, t.start_lat,
                       t.start_lon, t.end_lat, t.end_lon
                FROM trip t
                JOIN vehicle v ON v.tenant_id = t.tenant_id AND v.id = t.vehicle_id
                LEFT JOIN driver d ON d.tenant_id = t.tenant_id AND d.id = t.driver_id
                WHERE t.tenant_id = :t AND t.status = 'CLOSED' AND t.start_time >= :lo AND t.start_time < :hi
                  AND (t.start_time, t.id) > (:afterTime, :afterId)""");
        if (vehicleId != null) {
            sql.append(" AND t.vehicle_id = :vehicle");
        }
        sql.append(" ORDER BY t.start_time, t.id LIMIT :n");
        var statement = db.jdbc().sql(sql.toString()).param("t", TenantContext.requireTenantId())
                .param("lo", period.start().atOffset(ZoneOffset.UTC)).param("hi", period.end().atOffset(ZoneOffset.UTC))
                .param("afterTime", afterTime.atOffset(ZoneOffset.UTC)).param("afterId", afterId).param("n", size);
        if (vehicleId != null) {
            statement = statement.param("vehicle", vehicleId);
        }
        return statement.query((rs, n) -> {
            Double startLat = (Double) rs.getObject("start_lat");
            Double startLon = (Double) rs.getObject("start_lon");
            Double endLat = (Double) rs.getObject("end_lat");
            Double endLon = (Double) rs.getObject("end_lon");
            return new TripLine(rs.getLong("id"), rs.getObject("start_time", OffsetDateTime.class),
                    rs.getObject("end_time", OffsetDateTime.class), rs.getString("reg_no"), rs.getString("vehicle_name"),
                    rs.getString("driver_name"), rs.getString("driver_tag"), rs.getInt("distance_m"),
                    rs.getString("distance_source"), rs.getDouble("max_speed_kmh"), rs.getInt("idle_s"), startLat,
                    startLon, endLat, endLon, sites.at(startLat, startLon), sites.at(endLat, endLon));
        }).list();
    }

    public Places.Resolver places() {
        return places.current();
    }

    static double round1(double value) {
        return Math.round(value * 10) / 10.0;
    }
}
