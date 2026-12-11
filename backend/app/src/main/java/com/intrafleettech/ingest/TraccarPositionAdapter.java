package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Traccar's position JSON (forwarded, or rebuilt from tc_positions by the tailer) to canonical records.
 *
 * <p>Traccar renames some Teltonika readings and converts their units (checked against Traccar 6.18.1's
 * TeltonikaProtocolDecoder). This adapter turns each one back into the raw AVL ID and value, then applies our
 * {@link AvlDictionary}, so every gateway goes through the same conversion table. Devices are registered in Traccar
 * with no model, which keeps all model-specific readings (engine data, 12, 24, 80, 252) raw as "io&lt;id&gt;".
 */
public final class TraccarPositionAdapter {

    private static final double KNOTS_TO_KMH = 1.852;

    /** Values Traccar computes itself, or diagnostics kept elsewhere: not readings from the tracker. */
    private static final Set<String> IGNORED = Set.of("raw", "distance", "totalDistance", "hours", "motionTime",
            "sat", "priority", "event", "archive", "result");

    private TraccarPositionAdapter() {
    }

    /**
     * The text of a tracker's reply to a command, if this "position" is one. Traccar reports a reply (Codec 12) as a
     * position carrying a "result" attribute, with the tracker's last known place copied in and the time of the
     * reply as its time. It is not a position: stored as one it would put the vehicle at an old place at a new time.
     */
    public static java.util.Optional<String> commandReply(JsonNode position) {
        JsonNode result = position.path("attributes").path("result");
        return result.isMissingNode() || result.isNull() ? java.util.Optional.empty() : java.util.Optional.of(result.asText());
    }

    public static TelemetryRecord toRecord(String imei, JsonNode position, TelemetryRecord.Source source) {
        JsonNode attributes = position.path("attributes");
        Map<String, Object> readings = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = attributes.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            putAttribute(readings, field.getKey(), field.getValue());
        }

        Integer satellites = attributes.has("sat") ? attributes.get("sat").asInt() : null;
        boolean fix = position.path("valid").asBoolean(false)
                && (satellites == null || satellites > 0)
                && AvlDictionary.gnssAllowsFix(readings);
        double lat = position.path("latitude").asDouble(0);
        double lon = position.path("longitude").asDouble(0);
        if (lat == 0 && lon == 0) {
            fix = false;
        }
        JsonNode id = position.path("id");
        return new TelemetryRecord(
                imei,
                parseTime(position.path("deviceTime")),
                parseTime(position.path("serverTime")),
                fix ? lat : null,
                fix ? lon : null,
                position.hasNonNull("altitude") ? (int) Math.round(position.get("altitude").asDouble()) : null,
                Math.round(position.path("speed").asDouble(0) * KNOTS_TO_KMH * 10) / 10.0,
                position.hasNonNull("course") ? (int) Math.round(position.get("course").asDouble()) % 360 : null,
                satellites,
                fix,
                attributes.path("event").asInt(0),
                attributes.has("priority") ? attributes.get("priority").asInt() : null,
                readings,
                source,
                // Traccar forwards a position before it stores it, so a forwarded one has id 0: no reference.
                id.isMissingNode() || id.isNull() || id.asLong(0) == 0 ? null : "traccar:" + id.asText());
    }

    private static void putAttribute(Map<String, Object> readings, String key, JsonNode value) {
        if (IGNORED.contains(key) || value.isNull()) {
            return;
        }
        switch (key) {
            case "ignition" -> AvlDictionary.put(readings, 239, value.asBoolean() ? 1 : 0);
            case "motion" -> AvlDictionary.put(readings, 240, value.asBoolean() ? 1 : 0);
            case "in1" -> AvlDictionary.put(readings, 1, value.asBoolean() ? 1 : 0);
            case "rssi" -> AvlDictionary.put(readings, 21, value.asLong());
            case "power" -> AvlDictionary.put(readings, 66, Math.round(value.asDouble() * 1000));
            case "battery" -> AvlDictionary.put(readings, 67, Math.round(value.asDouble() * 1000));
            case "odometer" -> AvlDictionary.put(readings, 16, value.asLong());
            case "tripOdometer" -> AvlDictionary.put(readings, 199, value.asLong());
            case "operator" -> AvlDictionary.put(readings, 241, value.asLong());
            case "pdop" -> AvlDictionary.put(readings, 181, Math.round(value.asDouble() * 10));
            case "hdop" -> AvlDictionary.put(readings, 182, Math.round(value.asDouble() * 10));
            // Traccar reads the 8 tag bytes little-endian; reverse to the order the tracker sent them.
            case "driverUniqueId" -> AvlDictionary.put(readings, 78,
                    Long.reverseBytes(Long.parseUnsignedLong(value.asText(), 16)));
            case "alarm" -> putAlarms(readings, value.asText());
            default -> putOther(readings, key, value);
        }
    }

    /** Traccar turns harsh-driving events (AVL 253) into alarms; turn them back. Other alarms are kept as text. */
    private static void putAlarms(Map<String, Object> readings, String alarms) {
        StringBuilder other = new StringBuilder();
        for (String alarm : alarms.split(",")) {
            switch (alarm.trim()) {
                case "hardAcceleration" -> AvlDictionary.put(readings, 253, 1);
                case "hardBraking" -> AvlDictionary.put(readings, 253, 2);
                case "hardCornering" -> AvlDictionary.put(readings, 253, 3);
                case "" -> { }
                default -> other.append(other.isEmpty() ? "" : ",").append(alarm.trim());
            }
        }
        if (!other.isEmpty()) {
            readings.put("gateway_alarm", other.toString());
        }
    }

    private static void putOther(Map<String, Object> readings, String key, JsonNode value) {
        if (key.startsWith("io") && key.length() > 2 && key.substring(2).chars().allMatch(Character::isDigit)) {
            int avlId = Integer.parseInt(key.substring(2));
            if (value.isNumber()) {
                AvlDictionary.put(readings, avlId, value.asLong());
            } else {
                AvlDictionary.putBytes(readings, avlId, value.asText());
            }
            return;
        }
        // A name Traccar added that we have no mapping for: keep it visible rather than lose it.
        readings.put("gw_" + key, value.isNumber() ? value.numberValue() : value.isBoolean() ? value.asBoolean() : value.asText());
    }

    /** Traccar dates: ISO-8601 with offset (forwarder) or epoch milliseconds. */
    static Instant parseTime(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            throw new IllegalArgumentException("missing timestamp");
        }
        if (node.isNumber()) {
            return Instant.ofEpochMilli(node.asLong());
        }
        String text = node.asText();
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            return OffsetDateTime.parse(text, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss[.SSS]XX")).toInstant();
        }
    }
}
