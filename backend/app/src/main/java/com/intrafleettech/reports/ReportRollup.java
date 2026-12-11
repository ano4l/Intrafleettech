package com.intrafleettech.reports;

import com.intrafleettech.config.DataSourceConfig.SystemDb;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.TreeSet;

/**
 * Keeps {@code report_vehicle_day} and {@code report_driver_day} equal to what the trips and events say (progress.md Phase 8, item 5).
 *
 * <p>Database triggers append a mark to {@code report_dirty} whenever a closed trip or a driving event of a
 * client's day changes, in the same transaction as the change. A refresh deletes the marks it can see and adds up
 * each marked day again from the trips and events, replacing that day's rows. Adding a day up again is the same
 * whatever happened to it (a replay, a removed trip, a driver given to a tag), so nothing here has to understand
 * what changed.
 *
 * <p>Why this cannot miss a change: a mark commits together with its change. A refresh deletes only marks that
 * are committed, and reads the trips after deleting them, so it sees every change whose mark it deleted. A change
 * that commits later brings its own mark, which the next refresh takes.
 */
@Service
public class ReportRollup {

    private record Mark(long tenantId, LocalDate day) implements Comparable<Mark> {
        @Override
        public int compareTo(Mark other) {
            int byTenant = Long.compare(tenantId, other.tenantId);
            return byTenant != 0 ? byTenant : day.compareTo(other.day);
        }
    }

    /**
     * One day's closed trips and driving events added up per vehicle or per driver. The day's first and last
     * moment come as parameters, so the trips and events are found by their time index.
     */
    private static String addUp(String table, String key, String tripKey, String eventKey) {
        return """
                WITH tr AS (
                    SELECT %3$s AS k, count(*) AS trips, sum(trip.distance_m) AS distance_m,
                           sum(EXTRACT(EPOCH FROM trip.end_time - trip.start_time))::int AS duration_s,
                           sum(trip.idle_s) AS idle_s, max(trip.max_speed_kmh) AS max_speed_kmh,
                           max(trip.end_time) AS last_end
                    FROM trip
                    WHERE trip.tenant_id = :t AND trip.start_time >= :lo AND trip.start_time < :hi
                      AND trip.status = 'CLOSED' AND trip.vehicle_id IS NOT NULL
                    GROUP BY 1),
                ev AS (
                    SELECT %4$s AS k,
                           count(*) FILTER (WHERE event.type IN ('OVERSPEED', 'DEVICE_OVERSPEED')) AS overspeed_count,
                           COALESCE(sum(EXTRACT(EPOCH FROM COALESCE(event.end_time, event.start_time) - event.start_time))
                               FILTER (WHERE event.type IN ('OVERSPEED', 'DEVICE_OVERSPEED')), 0)::int AS overspeed_s,
                           max(CASE WHEN event.type = 'OVERSPEED' THEN
                               CASE WHEN jsonb_typeof(event.payload->'maxSpeedKmh') = 'number'
                                    THEN (event.payload->>'maxSpeedKmh')::real ELSE 0 END
                               - CASE WHEN jsonb_typeof(event.payload->'limitKmh') = 'number'
                                      THEN (event.payload->>'limitKmh')::numeric::int ELSE 0 END END) AS overspeed_worst_over,
                           count(*) FILTER (WHERE event.type = 'HARSH_ACCELERATION') AS harsh_acceleration,
                           count(*) FILTER (WHERE event.type = 'HARSH_BRAKING') AS harsh_braking,
                           count(*) FILTER (WHERE event.type = 'HARSH_CORNERING') AS harsh_cornering
                    FROM event
                    WHERE event.tenant_id = :t AND event.start_time >= :lo AND event.start_time < :hi
                      -- A tracker-reported overspeed that a server-detected one stands for is not a second episode.
                      AND event.merged_into IS NULL AND event.vehicle_id IS NOT NULL
                      AND event.type IN ('OVERSPEED', 'DEVICE_OVERSPEED', 'HARSH_ACCELERATION', 'HARSH_BRAKING',
                                         'HARSH_CORNERING')
                    GROUP BY 1)
                INSERT INTO %1$s (tenant_id, day, %2$s, trips, distance_m, duration_s, idle_s, max_speed_kmh, last_end,
                    overspeed_count, overspeed_s, overspeed_worst_over, harsh_acceleration, harsh_braking, harsh_cornering)
                SELECT :t, CAST(:day AS date), COALESCE(tr.k, ev.k), COALESCE(tr.trips, 0), COALESCE(tr.distance_m, 0),
                       COALESCE(tr.duration_s, 0), COALESCE(tr.idle_s, 0), COALESCE(tr.max_speed_kmh, 0), tr.last_end,
                       COALESCE(ev.overspeed_count, 0), COALESCE(ev.overspeed_s, 0), ev.overspeed_worst_over,
                       COALESCE(ev.harsh_acceleration, 0), COALESCE(ev.harsh_braking, 0), COALESCE(ev.harsh_cornering, 0)
                FROM tr FULL JOIN ev ON ev.k = tr.k""".formatted(table, key, tripKey, eventKey);
    }

    static final String ADD_UP_VEHICLES = addUp("report_vehicle_day", "vehicle_id", "trip.vehicle_id", "event.vehicle_id");
    static final String ADD_UP_DRIVERS = addUp("report_driver_day", "driver_id", "COALESCE(trip.driver_id, 0)",
            "COALESCE(event.driver_id, 0)");

    private final SystemDb db;
    private final MeterRegistry meters;

    public ReportRollup(SystemDb db, MeterRegistry meters) {
        this.db = db;
        this.meters = meters;
    }

    /**
     * Brings one client's days in [from, to] up to date. Called before a report is read, so a report never shows
     * less than what was stored when it was asked for.
     */
    public int refresh(long tenantId, LocalDate from, LocalDate to) {
        int days = 0;
        // Until nothing is left. Each round clears every mark of the days it adds up, so the rounds are bounded by
        // the days in the period, not by how many rows changed.
        for (int round = 0; round < 1_000; round++) {
            int done = batch(tenantId, from, to, 2_000);
            days += done;
            if (done == 0) {
                break;
            }
        }
        return days;
    }

    /** Takes up to {@code maxMarks} marks of any client; returns how many days were added up again. */
    public int refreshAny(int maxMarks) {
        return batch(null, null, null, maxMarks);
    }

    private int batch(Long tenantId, LocalDate from, LocalDate to, int maxMarks) {
        Integer days = db.tx().execute(status -> {
            String scope = tenantId == null ? "" : " WHERE tenant_id = :t AND day BETWEEN :from AND :to";
            var take = db.jdbc().sql("""
                    DELETE FROM report_dirty WHERE id IN (
                        SELECT id FROM report_dirty""" + scope + """
                         LIMIT :n FOR UPDATE SKIP LOCKED)
                    RETURNING tenant_id, day""").param("n", maxMarks);
            if (tenantId != null) {
                take = take.param("t", tenantId).param("from", from).param("to", to);
            }
            // In one order everywhere, so two refreshes that meet on the same days cannot wait on each other.
            TreeSet<Mark> marks = new TreeSet<>(take.query((rs, n) ->
                    new Mark(rs.getLong("tenant_id"), rs.getObject("day", LocalDate.class))).list());
            for (Mark mark : marks) {
                addUp(mark.tenantId(), mark.day());
            }
            return marks.size();
        });
        int done = days == null ? 0 : days;
        if (done > 0) {
            meters.counter("ift.reports.days_refreshed").increment(done);
        }
        return done;
    }

    private void addUp(long tenantId, LocalDate day) {
        // One at a time per client and day: the second of two refreshes waits, then adds up again.
        db.jdbc().sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", "report_day:" + tenantId + ":" + day).query((rs, n) -> 0).list();
        // The other marks of this day go too (a thousand changed trips of one day are one piece of work). Marks of
        // changes not yet committed are not seen here and stay for the next round.
        db.jdbc().sql("""
                        DELETE FROM report_dirty WHERE id IN (
                            SELECT id FROM report_dirty WHERE tenant_id = :t AND day = :day FOR UPDATE SKIP LOCKED)""")
                .param("t", tenantId).param("day", day).update();
        // The day's first and last moment in the client's time zone, worked out by the database: the same rule the
        // triggers use to decide which day a trip belongs to.
        record Bounds(OffsetDateTime lo, OffsetDateTime hi) {
        }
        Bounds bounds = db.jdbc().sql("""
                        SELECT (CAST(:day AS date)::timestamp AT TIME ZONE t.timezone) AS lo,
                               ((CAST(:day AS date) + 1)::timestamp AT TIME ZONE t.timezone) AS hi
                        FROM tenant t WHERE t.id = :t""")
                .param("t", tenantId).param("day", day).query(Bounds.class).optional().orElse(null);
        for (String table : new String[]{"report_vehicle_day", "report_driver_day"}) {
            db.jdbc().sql("DELETE FROM " + table + " WHERE tenant_id = :t AND day = :day")
                    .param("t", tenantId).param("day", day).update();
        }
        if (bounds == null) {
            return;
        }
        for (String addUp : new String[]{ADD_UP_VEHICLES, ADD_UP_DRIVERS}) {
            db.jdbc().sql(addUp).param("t", tenantId).param("day", day).param("lo", bounds.lo()).param("hi", bounds.hi())
                    .update();
        }
    }

    /** Marks every day of the client that has a trip or an event: after its time zone changed. */
    public void rebuild(long tenantId) {
        db.tx().executeWithoutResult(status -> {
            db.jdbc().sql("DELETE FROM report_dirty WHERE tenant_id = :t").param("t", tenantId).update();
            db.jdbc().sql("DELETE FROM report_vehicle_day WHERE tenant_id = :t").param("t", tenantId).update();
            db.jdbc().sql("DELETE FROM report_driver_day WHERE tenant_id = :t").param("t", tenantId).update();
            db.jdbc().sql("""
                            INSERT INTO report_dirty (tenant_id, day)
                            SELECT DISTINCT x.tenant_id, (x.start_time AT TIME ZONE t.timezone)::date
                            FROM (SELECT tenant_id, start_time FROM trip WHERE tenant_id = :t AND status = 'CLOSED'
                                  UNION ALL
                                  SELECT tenant_id, start_time FROM event WHERE tenant_id = :t) x
                            JOIN tenant t ON t.id = x.tenant_id""")
                    .param("t", tenantId).update();
        });
    }

    /** Marks waiting to be taken. */
    public long pending() {
        return db.jdbc().sql("SELECT count(*) FROM report_dirty").query(Long.class).single();
    }

}
