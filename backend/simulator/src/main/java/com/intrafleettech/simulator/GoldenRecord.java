package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.IoElement;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One Codec 8 Extended record carrying every reading the pilot uses, with fixed, recognisable values.
 * The app's integration tests assert these exact values after the record has gone through Traccar, so
 * <b>do not change them</b>.
 *
 * <p>The readings are available as {@link #READINGS}: AVL ID to {@link Reading} (byte size and unsigned
 * value), in wire order (1-byte, then 2-, 4- and 8-byte, each group in the order listed below).
 */
public final class GoldenRecord {

    /** Size in bytes and unsigned value of one golden reading. 8-byte values are the raw 64-bit pattern. */
    public record Reading(int size, long value) {
    }

    public static final int PRIORITY = 0;
    public static final double LONGITUDE = 31.0522;
    public static final double LATITUDE = -17.8292;
    /** Wire value of {@link #LONGITUDE} (degrees x 10,000,000). */
    public static final int LONGITUDE_FIXED = 310_522_000;
    /** Wire value of {@link #LATITUDE} (degrees x 10,000,000). */
    public static final int LATITUDE_FIXED = -178_292_000;
    public static final int ALTITUDE = 1490;
    public static final int ANGLE = 123;
    public static final int SATELLITES = 11;
    public static final int SPEED = 77;
    public static final int EVENT_IO_ID = 0;

    // 1-byte readings
    public static final long IGNITION_239 = 1;
    public static final long MOVEMENT_240 = 1;
    public static final long GSM_SIGNAL_21 = 4;
    public static final long GNSS_STATUS_69 = 1;
    public static final long DATA_MODE_80 = 1;
    public static final long DIGITAL_INPUT_1 = 1;
    public static final long CAN_SPEED_81 = 77;
    public static final long ACCELERATOR_82 = 33;
    public static final long FUEL_LEVEL_89 = 62;
    public static final long GREEN_DRIVING_TYPE_253 = 2;
    public static final long GREEN_DRIVING_VALUE_254 = 25;
    public static final long OVERSPEED_255 = 112;
    public static final long TRIP_250 = 1;
    public static final long UNPLUG_252 = 0;
    // 2-byte readings
    public static final long EXTERNAL_VOLTAGE_66 = 27_650;
    public static final long BATTERY_VOLTAGE_67 = 4_012;
    public static final long SPEED_24 = 77;
    public static final long RPM_85 = 1_450;
    public static final long FUEL_LEVEL_LITRES_84 = 3_105;
    public static final long COOLANT_TEMPERATURE_115 = 865;
    public static final long ENGINE_TEMPERATURE_110 = 254;
    public static final long PDOP_181 = 12;
    public static final long HDOP_182 = 8;
    // 4-byte readings
    public static final long TOTAL_ODOMETER_16 = 412_884_123L;
    public static final long TRIP_ODOMETER_199 = 154_321L;
    public static final long GSM_OPERATOR_241 = 64_804L;
    public static final long FUEL_CONSUMED_83 = 1_234_567L;
    public static final long TOTAL_MILEAGE_87 = 412_900_456L;
    public static final long ENGINE_WORKTIME_102 = 345_678L;
    public static final long TOTAL_MILEAGE_COUNTED_105 = 412_900_999L;
    public static final long FUEL_CONSUMED_COUNTED_107 = 1_234_999L;
    public static final long ENGINE_WORKTIME_COUNTED_103 = 345_999L;
    public static final long FUEL_USED_GPS_12 = 7_777L;
    // 8-byte readings
    public static final long DRIVER_TAG_78 = 0x01020304A1B2C3D4L;

    /** AVL ID to size/value, in wire order. Unmodifiable. */
    public static final Map<Integer, Reading> READINGS;

    static {
        Map<Integer, Reading> m = new LinkedHashMap<>();
        put(m, 1, 239, IGNITION_239);
        put(m, 1, 240, MOVEMENT_240);
        put(m, 1, 21, GSM_SIGNAL_21);
        put(m, 1, 69, GNSS_STATUS_69);
        put(m, 1, 80, DATA_MODE_80);
        put(m, 1, 1, DIGITAL_INPUT_1);
        put(m, 1, 81, CAN_SPEED_81);
        put(m, 1, 82, ACCELERATOR_82);
        put(m, 1, 89, FUEL_LEVEL_89);
        put(m, 1, 253, GREEN_DRIVING_TYPE_253);
        put(m, 1, 254, GREEN_DRIVING_VALUE_254);
        put(m, 1, 255, OVERSPEED_255);
        put(m, 1, 250, TRIP_250);
        put(m, 1, 252, UNPLUG_252);
        put(m, 2, 66, EXTERNAL_VOLTAGE_66);
        put(m, 2, 67, BATTERY_VOLTAGE_67);
        put(m, 2, 24, SPEED_24);
        put(m, 2, 85, RPM_85);
        put(m, 2, 84, FUEL_LEVEL_LITRES_84);
        put(m, 2, 115, COOLANT_TEMPERATURE_115);
        put(m, 2, 110, ENGINE_TEMPERATURE_110);
        put(m, 2, 181, PDOP_181);
        put(m, 2, 182, HDOP_182);
        put(m, 4, 16, TOTAL_ODOMETER_16);
        put(m, 4, 199, TRIP_ODOMETER_199);
        put(m, 4, 241, GSM_OPERATOR_241);
        put(m, 4, 83, FUEL_CONSUMED_83);
        put(m, 4, 87, TOTAL_MILEAGE_87);
        put(m, 4, 102, ENGINE_WORKTIME_102);
        put(m, 4, 105, TOTAL_MILEAGE_COUNTED_105);
        put(m, 4, 107, FUEL_CONSUMED_COUNTED_107);
        put(m, 4, 103, ENGINE_WORKTIME_COUNTED_103);
        put(m, 4, 12, FUEL_USED_GPS_12);
        put(m, 8, 78, DRIVER_TAG_78);
        READINGS = Collections.unmodifiableMap(m);
    }

    private static void put(Map<Integer, Reading> m, int size, int id, long value) {
        if (m.put(id, new Reading(size, value)) != null) {
            throw new IllegalStateException("Duplicate golden AVL ID " + id);
        }
    }

    private GoldenRecord() {
    }

    /** The golden record stamped with {@code time} (millisecond precision). */
    public static AvlRecord allPilotReadings(Instant time) {
        List<IoElement> io = new ArrayList<>(READINGS.size());
        READINGS.forEach((id, reading) -> io.add(IoElement.ofUnsigned(id, reading.size(), reading.value())));
        return new AvlRecord(time.toEpochMilli(), PRIORITY, LONGITUDE_FIXED, LATITUDE_FIXED, ALTITUDE, ANGLE,
                SATELLITES, SPEED, EVENT_IO_ID, io);
    }
}
