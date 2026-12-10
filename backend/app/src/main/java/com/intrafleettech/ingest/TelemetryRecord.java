package com.intrafleettech.ingest;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One tracker record in gateway-independent form (progress.md section 3.1). Every gateway adapter produces these;
 * the sink is the only consumer.
 *
 * @param lat      degrees, null when there is no valid fix
 * @param lon      degrees, null when there is no valid fix
 * @param speedKmh always km/h
 * @param readings readings by semantic key (section 3.2); unknown readings as io_&lt;AVL id&gt;
 */
public record TelemetryRecord(
        String imei,
        Instant deviceTime,
        Instant serverTime,
        Double lat,
        Double lon,
        Integer altitudeM,
        double speedKmh,
        Integer courseDeg,
        Integer satellites,
        boolean fixValid,
        int eventIoId,
        Integer priority,
        Map<String, Object> readings,
        Source source,
        String sourceRef
) {

    public enum Source { TRACCAR, TRACCAR_TAILER, OWN_GATEWAY, FLESPI }

    public TelemetryRecord {
        Objects.requireNonNull(imei, "imei");
        Objects.requireNonNull(deviceTime, "deviceTime");
        Objects.requireNonNull(serverTime, "serverTime");
        Objects.requireNonNull(source, "source");
        readings = Collections.unmodifiableMap(new LinkedHashMap<>(readings == null ? Map.of() : readings));
    }

    public Boolean booleanReading(String key) {
        return readings.get(key) instanceof Boolean b ? b : null;
    }

    public Long longReading(String key) {
        return readings.get(key) instanceof Number n ? n.longValue() : null;
    }

    public TelemetryRecord withSource(Source newSource, String newSourceRef) {
        return new TelemetryRecord(imei, deviceTime, serverTime, lat, lon, altitudeM, speedKmh, courseDeg, satellites,
                fixValid, eventIoId, priority, readings, newSource, newSourceRef);
    }
}
