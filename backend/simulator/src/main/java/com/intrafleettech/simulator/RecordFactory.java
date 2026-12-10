package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.IoElement;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Turns a {@link VehicleState} into a Codec 8 Extended {@link AvlRecord} with the readings a configured
 * Teltonika device of the given {@link TrackerModel} would send.
 *
 * <p>Readings are emitted in wire order (all 1-byte values, then 2-, 4- and 8-byte values) so that a record
 * survives an encode/decode round trip unchanged:
 * <ul>
 *   <li>1 byte: 239 ignition, 240 movement, 21 GSM signal, 69 GNSS status, 80 data mode,
 *       [FMC150: 81 CAN speed, 89 fuel level %], [255 overspeed, only for an overspeed event],
 *       [253 harsh-driving type and 254 its value, only for a harsh-driving event],
 *       [252 unplug, when the tracker is configured to send it]</li>
 *   <li>2 bytes: 66 external voltage mV, 67 battery voltage mV, 24 GNSS speed,
 *       [FMC150: 85 RPM, 115 coolant temperature 0.1 &deg;C]</li>
 *   <li>4 bytes: 16 total odometer m, 199 trip odometer m, 241 GSM operator code,
 *       [FMC150: 83 fuel consumed 0.1 L, 87 CAN total mileage m, 102 engine minutes]</li>
 *   <li>8 bytes: [FMC150: 78 driver tag, only when a tag is presented]</li>
 * </ul>
 *
 * <p>Derived values (voltages, RPM, coolant, GSM signal) are pure functions of the state, so the factory is
 * deterministic and thread-safe.
 */
public final class RecordFactory {

    public static final int IO_IGNITION = 239;
    public static final int IO_MOVEMENT = 240;
    public static final int IO_GSM_SIGNAL = 21;
    public static final int IO_GNSS_STATUS = 69;
    public static final int IO_DATA_MODE = 80;
    public static final int IO_EXTERNAL_VOLTAGE = 66;
    public static final int IO_BATTERY_VOLTAGE = 67;
    public static final int IO_SPEED = 24;
    public static final int IO_TOTAL_ODOMETER = 16;
    public static final int IO_TRIP_ODOMETER = 199;
    public static final int IO_GSM_OPERATOR = 241;
    public static final int IO_DRIVER_TAG = 78;
    public static final int IO_CAN_SPEED = 81;
    public static final int IO_RPM = 85;
    public static final int IO_FUEL_LEVEL = 89;
    public static final int IO_FUEL_CONSUMED = 83;
    public static final int IO_TOTAL_MILEAGE = 87;
    public static final int IO_ENGINE_MINUTES = 102;
    public static final int IO_COOLANT_TEMPERATURE = 115;
    public static final int IO_OVERSPEED = 255;
    public static final int IO_HARSH_TYPE = 253;
    public static final int IO_HARSH_VALUE = 254;
    public static final int IO_UNPLUG = 252;

    /** Econet Wireless Zimbabwe, MCC 648 / MNC 04. */
    public static final long OPERATOR_CODE = 64804;

    /** AVL IDs only an {@link TrackerModel#FMC150} sends. */
    public static final Set<Integer> CAN_IDS = Set.of(
            IO_DRIVER_TAG, IO_CAN_SPEED, IO_RPM, IO_FUEL_LEVEL, IO_FUEL_CONSUMED, IO_TOTAL_MILEAGE,
            IO_ENGINE_MINUTES, IO_COOLANT_TEMPERATURE);

    private final TrackerModel model;

    public RecordFactory(TrackerModel model) {
        this.model = Objects.requireNonNull(model, "model");
    }

    public TrackerModel model() {
        return model;
    }

    /**
     * Builds the record for {@code s}.
     *
     * @param eventIoId AVL ID that triggered the record (0 for periodic). Overridden to 255 when
     *                  {@link VehicleState#overspeedKmh()} is set, and to 253 when
     *                  {@link VehicleState#harshType()} is.
     * @param priority  0 low, 1 high, 2 panic
     */
    public AvlRecord record(VehicleState s, int eventIoId, int priority) {
        boolean fix = s.satellites() > 0;
        int latitude = fix ? toFixed(s.lat()) : 0;
        int longitude = fix ? toFixed(s.lon()) : 0;
        int altitude = fix ? s.altitudeM() : 0;
        int angle = fix ? Math.floorMod(s.headingDeg(), 360) : 0;
        int gnssSpeed = fix ? clamp(s.speedKmh(), 0, 0xFFFF) : 0;
        boolean can = model.hasCan();
        Integer overspeed = s.overspeedKmh();

        List<IoElement> io = new ArrayList<>(24);
        // 1 byte
        io.add(IoElement.ofUnsigned(IO_IGNITION, 1, s.ignition() ? 1 : 0));
        io.add(IoElement.ofUnsigned(IO_MOVEMENT, 1, s.moving() ? 1 : 0));
        io.add(IoElement.ofUnsigned(IO_GSM_SIGNAL, 1, fix ? 4 : 3));
        io.add(IoElement.ofUnsigned(IO_GNSS_STATUS, 1, fix ? 1 : 2));
        io.add(IoElement.ofUnsigned(IO_DATA_MODE, 1, s.moving() ? 1 : 0));
        if (can) {
            io.add(IoElement.ofUnsigned(IO_CAN_SPEED, 1, clamp(s.speedKmh(), 0, 255)));
            io.add(IoElement.ofUnsigned(IO_FUEL_LEVEL, 1, clamp(s.fuelPct(), 0, 100)));
        }
        if (overspeed != null) {
            io.add(IoElement.ofUnsigned(IO_OVERSPEED, 1, clamp(overspeed, 0, 255)));
        }
        if (s.harshType() != null) {
            io.add(IoElement.ofUnsigned(IO_HARSH_TYPE, 1, clamp(s.harshType(), 0, 255)));
            io.add(IoElement.ofUnsigned(IO_HARSH_VALUE, 1, clamp(s.harshValue(), 0, 255)));
        }
        if (s.unplugged() != null) {
            io.add(IoElement.ofUnsigned(IO_UNPLUG, 1, s.unplugged() ? 1 : 0));
        }
        // 2 bytes
        io.add(IoElement.ofUnsigned(IO_EXTERNAL_VOLTAGE, 2, s.ignition() ? 27_650 : 25_300));
        io.add(IoElement.ofUnsigned(IO_BATTERY_VOLTAGE, 2, s.ignition() ? 4_100 : 4_000));
        io.add(IoElement.ofUnsigned(IO_SPEED, 2, gnssSpeed));
        if (can) {
            io.add(IoElement.ofUnsigned(IO_RPM, 2, rpm(s)));
            io.add(IoElement.ofUnsigned(IO_COOLANT_TEMPERATURE, 2, s.ignition() ? 850 + Math.min(s.speedKmh(), 100) / 5 : 450));
        }
        // 4 bytes
        io.add(IoElement.ofUnsigned(IO_TOTAL_ODOMETER, 4, clamp(s.odometerM())));
        io.add(IoElement.ofUnsigned(IO_TRIP_ODOMETER, 4, clamp(s.tripOdometerM())));
        io.add(IoElement.ofUnsigned(IO_GSM_OPERATOR, 4, OPERATOR_CODE));
        if (can) {
            io.add(IoElement.ofUnsigned(IO_FUEL_CONSUMED, 4, clamp(Math.round(s.fuelUsedL() * 10))));
            io.add(IoElement.ofUnsigned(IO_TOTAL_MILEAGE, 4, clamp(s.odometerM())));
            io.add(IoElement.ofUnsigned(IO_ENGINE_MINUTES, 4, clamp(s.engineMinutes())));
        }
        // 8 bytes
        if (can && s.driverTag() != 0) {
            io.add(IoElement.ofUnsigned(IO_DRIVER_TAG, 8, s.driverTag()));
        }

        int event = overspeed != null ? IO_OVERSPEED : s.harshType() != null ? IO_HARSH_TYPE : eventIoId;
        return new AvlRecord(s.time().toEpochMilli(), priority, longitude, latitude, altitude, angle,
                clamp(s.satellites(), 0, 255), gnssSpeed, event, io);
    }

    private static int rpm(VehicleState s) {
        if (!s.ignition()) {
            return 0;
        }
        if (s.speedKmh() <= 0) {
            return 650;
        }
        return Math.min(2_200, 700 + s.speedKmh() * 9);
    }

    /** Degrees to the wire's degrees x 10,000,000, rounded. */
    static int toFixed(double degrees) {
        return (int) Math.round(degrees * 10_000_000.0);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clamp(long value) {
        return Math.max(0, Math.min(0xFFFF_FFFFL, value));
    }
}
