package com.intrafleettech.processing;

/**
 * What shapes the derived data for one vehicle: the client's trip rules, the vehicle's speed limit and tag rule,
 * the tracker's ignition source. The engine's result is a function of the positions and these values only.
 *
 * @param tripEndDelayMs a trip ends when ignition has been off for this long; a shorter off is a flicker
 * @param gapMs          a trip also ends when nothing was recorded for this long
 * @param minDistanceM   closed trips shorter than this are discarded
 * @param minDurationMs  closed trips briefer than this are discarded
 */
public record Settings(
        long tripEndDelayMs,
        long gapMs,
        int minDistanceM,
        long minDurationMs,
        int speedLimitKmh,
        boolean requiresDriverTag,
        IgnitionSource ignitionSource
) {

    public enum IgnitionSource { AUTO, IGNITION, MOVEMENT }

    /** Trip rules as in Traccar's defaults; speed limit of last resort. */
    public static final Settings DEFAULTS = new Settings(300_000, 3_600_000, 500, 300_000, 100, false, IgnitionSource.AUTO);

    public Settings withSpeedLimit(int kmh) {
        return new Settings(tripEndDelayMs, gapMs, minDistanceM, minDurationMs, kmh, requiresDriverTag, ignitionSource);
    }

    public Settings withRequiresDriverTag(boolean required) {
        return new Settings(tripEndDelayMs, gapMs, minDistanceM, minDurationMs, speedLimitKmh, required, ignitionSource);
    }

    public Settings withIgnitionSource(IgnitionSource source) {
        return new Settings(tripEndDelayMs, gapMs, minDistanceM, minDurationMs, speedLimitKmh, requiresDriverTag, source);
    }
}
