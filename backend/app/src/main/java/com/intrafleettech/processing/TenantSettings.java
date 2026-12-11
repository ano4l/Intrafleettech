package com.intrafleettech.processing;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * A client's processing rules, stored in {@code tenant.settings}. Every value is optional; a missing or unusable
 * one takes the default (progress.md P3-3, P3-4).
 *
 * @param tripEndIgnitionOffS  a trip ends when ignition has been off this long (default 300)
 * @param tripGapS             a trip also ends after this long without a record (default 3,600)
 * @param tripMinDistanceM     closed trips shorter than this are discarded (default 500)
 * @param tripMinDurationS     closed trips briefer than this are discarded (default 300)
 * @param defaultSpeedLimitKmh limit for vehicles that have none of their own (default 100)
 */
public record TenantSettings(
        @Min(30) @Max(3_600) Integer tripEndIgnitionOffS,
        @Min(600) @Max(86_400) Integer tripGapS,
        @Min(0) @Max(50_000) Integer tripMinDistanceM,
        @Min(0) @Max(3_600) Integer tripMinDurationS,
        @Min(10) @Max(200) Integer defaultSpeedLimitKmh
) {

    public static TenantSettings parse(JsonNode node) {
        return new TenantSettings(
                within(node, "tripEndIgnitionOffS", 30, 3_600),
                within(node, "tripGapS", 600, 86_400),
                within(node, "tripMinDistanceM", 0, 50_000),
                within(node, "tripMinDurationS", 0, 3_600),
                within(node, "defaultSpeedLimitKmh", 10, 200));
    }

    private static Integer within(JsonNode node, String key, int min, int max) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            return null;
        }
        int number = value.asInt();
        return number < min || number > max ? null : (Integer) number;
    }

    public Settings toSettings() {
        Settings d = Settings.DEFAULTS;
        return new Settings(
                tripEndIgnitionOffS == null ? d.tripEndDelayMs() : tripEndIgnitionOffS * 1000L,
                tripGapS == null ? d.gapMs() : tripGapS * 1000L,
                tripMinDistanceM == null ? d.minDistanceM() : tripMinDistanceM,
                tripMinDurationS == null ? d.minDurationMs() : tripMinDurationS * 1000L,
                defaultSpeedLimitKmh == null ? d.speedLimitKmh() : defaultSpeedLimitKmh,
                d.requiresDriverTag(),
                d.ignitionSource(),
                d.zones());
    }
}
