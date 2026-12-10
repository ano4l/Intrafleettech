package com.intrafleettech.ingest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The readings every gateway path must produce for the simulator's GoldenRecord (all pilot AVL IDs).
 * One table shared by the codec-adapter test, the Traccar-adapter test and the real-Traccar golden test.
 */
public final class GoldenExpectations {

    public static final double LAT = -17.8292;
    public static final double LON = 31.0522;
    public static final int ALTITUDE = 1490;
    public static final int COURSE = 123;
    public static final int SATELLITES = 11;
    public static final double SPEED_KMH = 77.0;

    public static final Map<String, Object> READINGS = new LinkedHashMap<>();

    static {
        READINGS.put("ignition", true);
        READINGS.put("movement", true);
        READINGS.put("gsm_signal", 4L);
        READINGS.put("gnss_status", 1L);
        READINGS.put("data_mode", 1L);
        READINGS.put("din1", true);
        READINGS.put("can_speed_kmh", 77L);
        READINGS.put("can_pedal_pct", 33L);
        READINGS.put("can_fuel_level_pct", 62L);
        READINGS.put("harsh_type", 2L);
        READINGS.put("harsh_value", 25L);
        READINGS.put("overspeed_kmh", 112L);
        READINGS.put("trip_event", 1L);
        READINGS.put("unplug", false);
        READINGS.put("ext_voltage_mv", 27650L);
        READINGS.put("battery_voltage_mv", 4012L);
        READINGS.put("gps_speed_kmh", 77L);
        READINGS.put("can_rpm", 1450L);
        READINGS.put("can_fuel_level_l", 310.5);
        READINGS.put("can_coolant_c", 86.5);
        READINGS.put("can_fuel_rate_lph", 25.4);
        READINGS.put("pdop", 1.2);
        READINGS.put("hdop", 0.8);
        READINGS.put("odometer_m", 412884123L);
        READINGS.put("trip_odometer_m", 154321L);
        READINGS.put("operator_code", 64804L);
        READINGS.put("can_fuel_used_l", 123456.7);
        READINGS.put("can_mileage_m", 412900456L);
        READINGS.put("can_engine_minutes", 345678L);
        READINGS.put("can_mileage_counted_m", 412900999L);
        READINGS.put("can_fuel_used_counted_l", 123499.9);
        READINGS.put("can_engine_minutes_counted", 345999L);
        READINGS.put("io_12", 7777L);
        READINGS.put("driver_tag", "01020304A1B2C3D4");
    }

    private GoldenExpectations() {
    }

    /** Compares numerically, so 77 (int, from JSON) and 77L are equal. */
    public static boolean same(Object expected, Object actual) {
        if (expected instanceof Number e && actual instanceof Number a) {
            return Math.abs(e.doubleValue() - a.doubleValue()) < 1e-9;
        }
        return expected.equals(actual);
    }
}
