package com.intrafleettech.ingest;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongFunction;

/**
 * Teltonika AVL IDs to semantic keys and units (progress.md section 3.2). Input is always the raw value as sent by
 * the tracker: unsigned for 1, 2 and 4 byte readings, the 8 bytes as a big-endian long for 8 byte readings.
 * IDs and scaling are [R] until confirmed on the bench (P5-2).
 */
public final class AvlDictionary {

    public static final String UNKNOWN_PREFIX = "io_";

    private record Entry(String key, LongFunction<Object> convert) {
    }

    private static final Map<Integer, Entry> ENTRIES = new HashMap<>();

    private static void raw(int id, String key) {
        ENTRIES.put(id, new Entry(key, v -> v));
    }

    private static void flag(int id, String key) {
        ENTRIES.put(id, new Entry(key, v -> v != 0));
    }

    private static void tenths(int id, String key) {
        ENTRIES.put(id, new Entry(key, v -> v / 10.0));
    }

    static {
        flag(239, "ignition");
        flag(240, "movement");
        flag(1, "din1");
        raw(21, "gsm_signal");
        raw(69, "gnss_status");
        raw(80, "data_mode");
        raw(66, "ext_voltage_mv");
        raw(67, "battery_voltage_mv");
        raw(24, "gps_speed_kmh");
        raw(16, "odometer_m");
        raw(199, "trip_odometer_m");
        raw(241, "operator_code");
        tenths(181, "pdop");
        tenths(182, "hdop");
        // Driver tag: 16 upper-case hex characters in the order the bytes arrive. 0 means no tag (dropped).
        ENTRIES.put(78, new Entry("driver_tag", v -> v == 0 ? null : String.format("%016X", v)));
        raw(255, "overspeed_kmh");
        raw(253, "harsh_type");
        raw(254, "harsh_value");
        raw(250, "trip_event");
        flag(252, "unplug");
        // Engine (CAN) readings, FMC150 only.
        raw(81, "can_speed_kmh");
        raw(82, "can_pedal_pct");
        raw(85, "can_rpm");
        tenths(84, "can_fuel_level_l");
        raw(89, "can_fuel_level_pct");
        tenths(83, "can_fuel_used_l");
        tenths(107, "can_fuel_used_counted_l");
        raw(87, "can_mileage_m");
        raw(105, "can_mileage_counted_m");
        raw(102, "can_engine_minutes");
        raw(103, "can_engine_minutes_counted");
        tenths(110, "can_fuel_rate_lph");
        ENTRIES.put(115, new Entry("can_coolant_c", v -> ((short) v) / 10.0));
    }

    private AvlDictionary() {
    }

    /** Adds the reading for one AVL ID to {@code readings}. Unknown IDs are kept raw as io_&lt;id&gt;. */
    public static void put(Map<String, Object> readings, int avlId, long rawValue) {
        Entry entry = ENTRIES.get(avlId);
        if (entry == null) {
            readings.put(UNKNOWN_PREFIX + avlId, rawValue);
            return;
        }
        Object value = entry.convert().apply(rawValue);
        if (value != null) {
            readings.put(entry.key(), value);
        }
    }

    /** Variable-length readings (Codec 8 Extended) are kept as hex under io_&lt;id&gt;. */
    public static void putBytes(Map<String, Object> readings, int avlId, String hex) {
        readings.put(UNKNOWN_PREFIX + avlId, hex);
    }

    public static boolean isKnown(int avlId) {
        return ENTRIES.containsKey(avlId);
    }

    public static Map<Integer, String> keys() {
        Map<Integer, String> keys = new LinkedHashMap<>();
        ENTRIES.forEach((id, entry) -> keys.put(id, entry.key()));
        return keys;
    }

    /** GNSS status 1 means "on with fix"; anything else (when the reading is present) means no usable fix. */
    public static boolean gnssAllowsFix(Map<String, Object> readings) {
        Object status = readings.get("gnss_status");
        return !(status instanceof Number n) || n.longValue() == 1;
    }
}
