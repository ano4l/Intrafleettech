package com.intrafleettech.ingest;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.IoElement;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Decoded Teltonika records (our own codec) to canonical records. Used by tests now and by an own gateway later. */
public final class AvlRecordAdapter {

    private AvlRecordAdapter() {
    }

    public static TelemetryRecord toRecord(String imei, AvlRecord record, Instant serverTime,
                                           TelemetryRecord.Source source, String sourceRef) {
        Map<String, Object> readings = new LinkedHashMap<>();
        for (IoElement io : record.io()) {
            if (io.variableLength()) {
                AvlDictionary.putBytes(readings, io.id(), io.hex());
            } else {
                AvlDictionary.put(readings, io.id(), io.length() == 8 ? io.signedValue() : io.unsignedValue());
            }
        }
        boolean fix = record.hasFix() && AvlDictionary.gnssAllowsFix(readings);
        return new TelemetryRecord(
                imei,
                record.timestamp(),
                serverTime,
                fix ? record.latitudeDegrees() : null,
                fix ? record.longitudeDegrees() : null,
                record.altitude(),
                record.speed(),
                record.angle(),
                record.satellites(),
                fix,
                record.eventIoId(),
                record.priority(),
                readings,
                source,
                sourceRef);
    }
}
