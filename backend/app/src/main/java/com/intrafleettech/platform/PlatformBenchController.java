package com.intrafleettech.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.ingest.AvlDictionary;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Intrafleettech staff: what one tracker actually sent in a period, for bench validation and measurement
 * (progress.md P5-2, P5-6). Everything is counted from the stored records; nothing here is an estimate except where
 * a field says so.
 *
 * <p>The checks of P5-2 map onto the report like this: readings and their value ranges (does each reading arrive,
 * in the expected unit); tags (is the tag on every record or only on change, and its stored value for the byte-order
 * check); gaps and late records (did a backlog after an outage arrive complete); events (overspeed 255 at start and
 * end); records per day and bytes per record (P5-6).
 */
@RestController
@RequestMapping("/api/v1/platform/devices/{id}")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class PlatformBenchController {

    static final Duration DEFAULT_WINDOW = Duration.ofHours(24);
    static final Duration MAX_WINDOW = Duration.ofDays(31);
    static final int MAX_RECORDS = 5000;

    /** The columns that were lifted out of the readings, put back so every reading is seen in one place. */
    private static final String ALL_READINGS = """
            (jsonb_strip_nulls(jsonb_build_object('ignition', p.ignition, 'movement', p.movement,
                    'odometer_m', p.odometer_m, 'ext_voltage_mv', p.ext_voltage_mv)) || p.readings)""";
    private static final String WINDOW = " FROM position p WHERE p.device_id = :d AND p.device_time >= :from AND p.device_time < :to";

    private final SystemDb db;
    private final ObjectMapper json;

    public PlatformBenchController(SystemDb db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /**
     * @param perDay       records divided by the length of the period in days
     * @param forwarded    records delivered by Traccar's forwarder
     * @param reconciled   records the forwarder did not deliver, recovered from Traccar's own table
     * @param lateRecords  records older than one that had already arrived: a backlog sent after newer data
     * @param delayP50S    seconds between a record's own time and its arrival, median; a backlog raises it
     */
    public record Totals(long records, OffsetDateTime first, OffsetDateTime last, double perDay, long withFix,
                         long forwarded, long reconciled, long lateRecords, Double delayP50S, Double delayP95S,
                         Double delayMaxS) {
    }

    public record Day(String day, long records) {
    }

    /** A stretch with no record; an outage shows here until its backlog has arrived. */
    public record Gap(OffsetDateTime from, OffsetDateTime to, long seconds) {
    }

    /**
     * @param share    part of all records that carry this reading, 0 to 1
     * @param min      smallest and largest value, for a numeric reading
     * @param distinct number of different values seen
     * @param last     the value in the newest record that carries it
     * @param known    false for a reading the dictionary has no name for (stored as io_&lt;AVL id&gt;)
     */
    public record Reading(String key, long records, double share, Double min, Double max, long distinct, String last,
                          boolean known) {
    }

    public record Tag(String value, long records, OffsetDateTime first, OffsetDateTime last) {
    }

    /**
     * @param eventIoId the AVL ID that caused the record (0, an ordinary periodic record, is left out)
     * @param key       its name in the dictionary, null when unknown
     * @param values    the values that reading had in those records, up to ten
     */
    public record Event(int eventIoId, String key, long records, OffsetDateTime first, OffsetDateTime last, List<String> values) {
    }

    public record Quarantined(String reason, long records) {
    }

    /**
     * @param avgRecordBytes       average size of this tracker's stored records in the period, uncompressed, no indexes
     * @param tableBytes           size on disk of all stored records of all trackers, indexes included
     * @param tableRecords         approximate number of records in it
     * @param tableBytesPerRecord  the two divided: what a record costs on disk today, compression included
     */
    public record Storage(Double avgRecordBytes, Long tableBytes, Long tableRecords, Double tableBytesPerRecord) {
    }

    public record BenchReport(long deviceId, String imei, String model, OffsetDateTime from, OffsetDateTime to,
                              Totals totals, List<Day> days, List<Gap> gaps, List<Reading> readings, List<Tag> tags,
                              List<Event> events, List<Quarantined> quarantined, Storage storage) {
    }

    private record Device(String imei, String model) {
    }

    private record EventRow(int eventIoId, long records, OffsetDateTime first, OffsetDateTime last) {
    }

    private record Window(OffsetDateTime from, OffsetDateTime to) {
    }

    private Device device(long id) {
        return db.jdbc().sql("SELECT imei, model FROM device WHERE id = :d").param("d", id).query(Device.class)
                .optional().orElseThrow(() -> ApiException.notFound("Device"));
    }

    private static Window window(Instant from, Instant to) {
        Instant end = to == null ? Instant.now() : to;
        Instant start = from == null ? end.minus(DEFAULT_WINDOW) : from;
        if (!start.isBefore(end)) {
            throw ApiException.badRequest("'from' must be before 'to'");
        }
        if (Duration.between(start, end).compareTo(MAX_WINDOW) > 0) {
            throw ApiException.badRequest("The period can be at most " + MAX_WINDOW.toDays() + " days");
        }
        return new Window(start.atOffset(ZoneOffset.UTC), end.atOffset(ZoneOffset.UTC));
    }

    @GetMapping("/bench-report")
    public BenchReport report(@PathVariable long id, @RequestParam(required = false) Instant from,
                              @RequestParam(required = false) Instant to) {
        Device device = device(id);
        Window w = window(from, to);
        double days = Duration.between(w.from(), w.to()).toSeconds() / 86400.0;

        Map<String, Object> t = db.jdbc().sql("""
                        SELECT count(*) AS records, min(p.device_time) AS first, max(p.device_time) AS last,
                               count(*) FILTER (WHERE p.fix_valid) AS with_fix,
                               count(*) FILTER (WHERE p.source = 'TRACCAR') AS forwarded,
                               count(*) FILTER (WHERE p.source = 'TRACCAR_TAILER') AS reconciled,
                               percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM p.server_time - p.device_time)) AS p50,
                               percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM p.server_time - p.device_time)) AS p95,
                               max(extract(epoch FROM p.server_time - p.device_time)) AS longest,
                               avg(pg_column_size(p.*)) AS avg_bytes""" + WINDOW)
                .param("d", id).param("from", w.from()).param("to", w.to()).query().singleRow();
        long records = ((Number) t.get("records")).longValue();
        long late = db.jdbc().sql("""
                        SELECT count(*) FROM (
                            SELECT p.device_time,
                                   max(p.device_time) OVER (ORDER BY p.ingest_seq ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS newest_before
                            """ + WINDOW + ") s WHERE s.device_time < s.newest_before")
                .param("d", id).param("from", w.from()).param("to", w.to()).query(Long.class).single();
        Totals totals = new Totals(records, time(t.get("first")), time(t.get("last")),
                Math.round(records / days * 10) / 10.0, ((Number) t.get("with_fix")).longValue(),
                ((Number) t.get("forwarded")).longValue(), ((Number) t.get("reconciled")).longValue(), late,
                number(t.get("p50")), number(t.get("p95")), number(t.get("longest")));

        List<Day> perDay = db.jdbc().sql("""
                        SELECT to_char(date_trunc('day', p.device_time AT TIME ZONE 'UTC'), 'YYYY-MM-DD') AS day, count(*) AS records
                        """ + WINDOW + " GROUP BY 1 ORDER BY 1")
                .param("d", id).param("from", w.from()).param("to", w.to()).query(Day.class).list();

        List<Gap> gaps = db.jdbc().sql("""
                        SELECT s.device_time AS "from", s.next_time AS "to",
                               extract(epoch FROM s.next_time - s.device_time)::bigint AS seconds
                        FROM (SELECT p.device_time, lead(p.device_time) OVER (ORDER BY p.device_time) AS next_time
                        """ + WINDOW + ") s WHERE s.next_time IS NOT NULL ORDER BY 3 DESC, 1 LIMIT 5")
                .param("d", id).param("from", w.from()).param("to", w.to()).query(Gap.class).list();

        List<Reading> readings = db.jdbc().sql("""
                        SELECT e.key, count(*) AS records, count(*)::float8 / :total AS share,
                               min(CASE WHEN jsonb_typeof(e.value) = 'number' THEN (e.value #>> '{}')::float8 END) AS min,
                               max(CASE WHEN jsonb_typeof(e.value) = 'number' THEN (e.value #>> '{}')::float8 END) AS max,
                               count(DISTINCT e.value) AS "distinct",
                               (array_agg(e.value #>> '{}' ORDER BY p.device_time DESC))[1] AS last,
                               e.key NOT LIKE :unknown AS known
                        FROM position p CROSS JOIN LATERAL jsonb_each(""" + ALL_READINGS + """
                        ) e
                        WHERE p.device_id = :d AND p.device_time >= :from AND p.device_time < :to
                        GROUP BY e.key ORDER BY e.key""")
                .param("total", Math.max(1, records)).param("unknown", AvlDictionary.UNKNOWN_PREFIX + "%")
                .param("d", id).param("from", w.from()).param("to", w.to()).query(Reading.class).list();

        List<Tag> tags = db.jdbc().sql("""
                        SELECT p.readings ->> 'driver_tag' AS value, count(*) AS records, min(p.device_time) AS first,
                               max(p.device_time) AS last
                        """ + WINDOW + " AND jsonb_exists(p.readings, 'driver_tag') GROUP BY 1 ORDER BY 3")
                .param("d", id).param("from", w.from()).param("to", w.to()).query(Tag.class).list();

        Map<Integer, String> names = AvlDictionary.keys();
        List<EventRow> eventRows = db.jdbc().sql("""
                        SELECT p.event_io_id, count(*) AS records, min(p.device_time) AS first, max(p.device_time) AS last
                        """ + WINDOW + " AND p.event_io_id <> 0 GROUP BY 1 ORDER BY 1")
                .param("d", id).param("from", w.from()).param("to", w.to()).query(EventRow.class).list();
        List<Event> events = eventRows.stream().map(row -> {
            String key = names.get(row.eventIoId());
            // jsonb_exists, not the "?" operator: a bare question mark is a parameter to the JDBC layer.
            List<String> values = key == null ? List.<String>of() : db.jdbc().sql("SELECT DISTINCT " + ALL_READINGS
                            + " ->> :key" + WINDOW + " AND p.event_io_id = :io AND jsonb_exists(" + ALL_READINGS + ", :key) ORDER BY 1 LIMIT 10")
                    .param("key", key).param("io", row.eventIoId()).param("d", id).param("from", w.from()).param("to", w.to())
                    .query(String.class).list();
            return new Event(row.eventIoId(), key, row.records(), row.first(), row.last(), values);
        }).toList();

        List<Quarantined> quarantined = db.jdbc().sql("""
                        SELECT reason, count(*) AS records FROM position_quarantine
                        WHERE imei = :imei AND received_at >= :from AND received_at < :to GROUP BY reason ORDER BY reason""")
                .param("imei", device.imei()).param("from", w.from()).param("to", w.to()).query(Quarantined.class).list();

        return new BenchReport(id, device.imei(), device.model(), w.from(), w.to(), totals, perDay, gaps, readings, tags,
                events, quarantined, storage(number(t.get("avg_bytes"))));
    }

    private Storage storage(Double avgRecordBytes) {
        try {
            Map<String, Object> row = db.jdbc().sql("""
                            SELECT hypertable_size('position') AS bytes, approximate_row_count('position') AS records""")
                    .query().singleRow();
            long bytes = ((Number) row.get("bytes")).longValue();
            long records = ((Number) row.get("records")).longValue();
            // The approximate count comes from table statistics and is 0 until the table has been analysed.
            return new Storage(avgRecordBytes, bytes, records, records > 0 ? Math.round(bytes * 10.0 / records) / 10.0 : null);
        } catch (RuntimeException e) {
            return new Storage(avgRecordBytes, null, null, null);
        }
    }

    /**
     * @param readings every reading of the record by its dictionary name, converted to our units
     */
    public record StoredRecord(OffsetDateTime deviceTime, OffsetDateTime serverTime, Double lat, Double lon,
                               Integer altitudeM, double speedKmh, Integer course, Integer satellites, boolean fixValid,
                               int eventIoId, Integer priority, String source, JsonNode readings) {
    }

    /** The stored records of a tracker, oldest first: for comparing value by value with another decoder. */
    @GetMapping("/records")
    public List<StoredRecord> records(@PathVariable long id, @RequestParam(required = false) Instant from,
                                      @RequestParam(required = false) Instant to,
                                      @RequestParam(defaultValue = "500") int limit) {
        device(id);
        Window w = window(from, to);
        return db.jdbc().sql("""
                        SELECT p.device_time, p.server_time, p.lat, p.lon, p.altitude_m, p.speed_kmh, p.course, p.satellites,
                               p.fix_valid, p.event_io_id, p.priority, p.source,
                               """ + ALL_READINGS + "::text AS readings" + WINDOW + " ORDER BY p.device_time LIMIT :n")
                .param("d", id).param("from", w.from()).param("to", w.to())
                .param("n", Math.max(1, Math.min(limit, MAX_RECORDS)))
                .query((rs, n) -> new StoredRecord(
                        rs.getObject("device_time", OffsetDateTime.class), rs.getObject("server_time", OffsetDateTime.class),
                        (Double) rs.getObject("lat"), (Double) rs.getObject("lon"), (Integer) rs.getObject("altitude_m"),
                        rs.getDouble("speed_kmh"), intOrNull(rs.getObject("course")), intOrNull(rs.getObject("satellites")),
                        rs.getBoolean("fix_valid"), rs.getInt("event_io_id"), intOrNull(rs.getObject("priority")),
                        rs.getString("source"), readTree(rs.getString("readings"))))
                .list();
    }

    private JsonNode readTree(String text) {
        try {
            return json.readTree(text);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private static Integer intOrNull(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    private static Double number(Object value) {
        return value == null ? null : Math.round(((Number) value).doubleValue() * 10) / 10.0;
    }

    private static OffsetDateTime time(Object value) {
        return switch (value) {
            case null -> null;
            case OffsetDateTime time -> time;
            case java.sql.Timestamp stamp -> stamp.toInstant().atOffset(ZoneOffset.UTC);
            default -> throw new IllegalStateException("unexpected time type " + value.getClass());
        };
    }
}
