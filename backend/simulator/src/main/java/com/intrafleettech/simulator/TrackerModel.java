package com.intrafleettech.simulator;

/**
 * Simulated Teltonika device models.
 *
 * <ul>
 *   <li>{@link #FMC150}: CAN-bus tracker. Sends engine and driver readings (RPM, fuel, coolant, driver tag...).</li>
 *   <li>{@link #FMC920}: basic GNSS tracker. Sends only the common readings.</li>
 * </ul>
 */
public enum TrackerModel {
    FMC150,
    FMC920;

    /** True when the model reads the vehicle's CAN bus and carries the engine/driver readings. */
    public boolean hasCan() {
        return this == FMC150;
    }
}
