package com.intrafleettech.codec;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * One Teltonika AVL record.
 *
 * @param timestampMillis milliseconds since 1970-01-01 UTC (device clock)
 * @param priority        0 low, 1 high, 2 panic
 * @param longitude       degrees x 10,000,000, signed. Longitude precedes latitude on the wire.
 * @param latitude        degrees x 10,000,000, signed
 * @param altitude        metres, signed
 * @param angle           heading in degrees
 * @param satellites      satellites in use; 0 means no valid fix
 * @param speed           km/h
 * @param eventIoId       AVL ID that caused the record; 0 for a periodic record
 * @param io              readings, in wire order
 */
public record AvlRecord(
        long timestampMillis,
        int priority,
        int longitude,
        int latitude,
        int altitude,
        int angle,
        int satellites,
        int speed,
        int eventIoId,
        List<IoElement> io
) {

    public AvlRecord {
        io = List.copyOf(io);
    }

    public Instant timestamp() {
        return Instant.ofEpochMilli(timestampMillis);
    }

    public double latitudeDegrees() {
        return latitude / 10_000_000.0;
    }

    public double longitudeDegrees() {
        return longitude / 10_000_000.0;
    }

    public boolean hasFix() {
        return satellites > 0 && !(latitude == 0 && longitude == 0);
    }

    public Optional<IoElement> ioElement(int id) {
        return io.stream().filter(element -> element.id() == id).findFirst();
    }
}
