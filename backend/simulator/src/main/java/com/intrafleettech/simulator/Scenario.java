package com.intrafleettech.simulator;

import java.util.Arrays;
import java.util.Locale;

/**
 * Driving scenarios produced by {@link ScenarioGenerator}. Offline/backlog behaviour is not a scenario: it is a
 * {@link ScenarioRunner} option ({@link ScenarioRunner.RunOptions#offlineAfterRecords()}).
 */
public enum Scenario {
    /** Drive the route at ~80 km/h with a 30-minute fuel stop half-way; ignition on throughout. */
    NORMAL,
    /** Three short trips, each followed by ignition off and 10 minutes parked. */
    IGNITION_CYCLES,
    /** Normal driving with one 2-minute burst at 115-125 km/h: one overspeed event (AVL 255) at its start and one at its end. */
    OVERSPEED,
    /** Driver tag A presented at ignition on, swapped to tag B after a stop half-way, removed at ignition off (FMC150 only reports tags). */
    DRIVER_TAGS,
    /** Normal driving with a 10-minute stretch without GNSS fix (satellites 0, position 0/0, speed 0). */
    NO_FIX,
    /** {@link #NORMAL} plus one final record dated 30 days after the last one. */
    FUTURE_TIMESTAMP,
    /** {@link #NORMAL} records; the runner sends every 5th packet twice (see {@link #DUPLICATE_EVERY}). */
    DUPLICATES,
    /**
     * One trip with three harsh-driving events (AVL 253): acceleration a quarter of the way, braking half-way,
     * cornering three quarters of the way.
     */
    HARSH_DRIVING,
    /**
     * Drive half-way, ignition off, the tracker is unplugged from the vehicle's supply for 10 minutes (AVL 252:
     * one event when it is unplugged, one when it is plugged back), then the rest of the route.
     */
    POWER_UNPLUG;

    /** For {@link #DUPLICATES}: every n-th packet is sent twice. */
    public static final int DUPLICATE_EVERY = 5;

    /** Case-insensitive; accepts '-' for '_' (e.g. {@code no-fix}). */
    public static Scenario parse(String name) {
        String normalized = name.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown scenario '" + name + "', expected one of "
                    + Arrays.toString(values()));
        }
    }
}
