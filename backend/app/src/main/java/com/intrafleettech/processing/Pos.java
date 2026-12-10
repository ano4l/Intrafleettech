package com.intrafleettech.processing;

import java.time.Instant;

/**
 * One stored position as the engine reads it: the columns and the few readings the detectors use.
 *
 * @param canMileageM engine mileage in metres (AVL 87, else 105), null when the vehicle does not deliver it
 * @param driverTag   16 hex characters, null when no tag is presented
 */
public record Pos(
        Instant time,
        int eventIoId,
        long tenantId,
        Long vehicleId,
        Double lat,
        Double lon,
        double speedKmh,
        boolean fixValid,
        Boolean ignition,
        Boolean movement,
        Long odometerM,
        Long canMileageM,
        String driverTag,
        Double overspeedKmh,
        Integer harshType,
        Double harshValue,
        Boolean unplug
) {

    public long ms() {
        return time.toEpochMilli();
    }
}
