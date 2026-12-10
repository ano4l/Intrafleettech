package com.intrafleettech.simulator;

import java.time.Instant;

/**
 * Mutable snapshot of a simulated vehicle, turned into an {@link com.intrafleettech.codec.AvlRecord} by
 * {@link RecordFactory}.
 *
 * <p>Design choice: a mutable class with fluent accessors. Each property has a getter named after the property
 * ({@code speedKmh()}) and a setter of the same name taking a value and returning {@code this}
 * ({@code speedKmh(80)}), so states can be built in one expression:
 * <pre>{@code
 * new VehicleState().time(t).lat(-17.8).lon(31.0).speedKmh(80).satellites(10).ignition(true).moving(true)
 * }</pre>
 * Use {@link #copy()} to take an independent snapshot. Not thread-safe.
 *
 * <p>Defaults: epoch time, position 0/0, 10 satellites, ignition off, not moving, no driver tag, fuel 50 %,
 * everything else zero, no overspeed event.
 */
public final class VehicleState {

    private Instant time = Instant.EPOCH;
    private double lat;
    private double lon;
    private int altitudeM;
    private int headingDeg;
    private int speedKmh;
    private int satellites = 10;
    private boolean ignition;
    private boolean moving;
    private long odometerM;
    private long tripOdometerM;
    private long driverTag;
    private int fuelPct = 50;
    private double fuelUsedL;
    private long engineMinutes;
    private Integer overspeedKmh;
    private Integer harshType;
    private int harshValue;
    private Boolean unplugged;

    public VehicleState() {
    }

    /** An independent copy of this state. */
    public VehicleState copy() {
        VehicleState c = new VehicleState();
        c.time = time;
        c.lat = lat;
        c.lon = lon;
        c.altitudeM = altitudeM;
        c.headingDeg = headingDeg;
        c.speedKmh = speedKmh;
        c.satellites = satellites;
        c.ignition = ignition;
        c.moving = moving;
        c.odometerM = odometerM;
        c.tripOdometerM = tripOdometerM;
        c.driverTag = driverTag;
        c.fuelPct = fuelPct;
        c.fuelUsedL = fuelUsedL;
        c.engineMinutes = engineMinutes;
        c.overspeedKmh = overspeedKmh;
        c.harshType = harshType;
        c.harshValue = harshValue;
        c.unplugged = unplugged;
        return c;
    }

    public Instant time() {
        return time;
    }

    public VehicleState time(Instant time) {
        this.time = time;
        return this;
    }

    public double lat() {
        return lat;
    }

    public VehicleState lat(double lat) {
        this.lat = lat;
        return this;
    }

    public double lon() {
        return lon;
    }

    public VehicleState lon(double lon) {
        this.lon = lon;
        return this;
    }

    public int altitudeM() {
        return altitudeM;
    }

    public VehicleState altitudeM(int altitudeM) {
        this.altitudeM = altitudeM;
        return this;
    }

    public int headingDeg() {
        return headingDeg;
    }

    public VehicleState headingDeg(int headingDeg) {
        this.headingDeg = headingDeg;
        return this;
    }

    public int speedKmh() {
        return speedKmh;
    }

    public VehicleState speedKmh(int speedKmh) {
        this.speedKmh = speedKmh;
        return this;
    }

    public int satellites() {
        return satellites;
    }

    public VehicleState satellites(int satellites) {
        this.satellites = satellites;
        return this;
    }

    public boolean ignition() {
        return ignition;
    }

    public VehicleState ignition(boolean ignition) {
        this.ignition = ignition;
        return this;
    }

    public boolean moving() {
        return moving;
    }

    public VehicleState moving(boolean moving) {
        this.moving = moving;
        return this;
    }

    public long odometerM() {
        return odometerM;
    }

    public VehicleState odometerM(long odometerM) {
        this.odometerM = odometerM;
        return this;
    }

    public long tripOdometerM() {
        return tripOdometerM;
    }

    public VehicleState tripOdometerM(long tripOdometerM) {
        this.tripOdometerM = tripOdometerM;
        return this;
    }

    /** iButton / RFID driver identifier; 0 means no tag presented. */
    public long driverTag() {
        return driverTag;
    }

    public VehicleState driverTag(long driverTag) {
        this.driverTag = driverTag;
        return this;
    }

    public int fuelPct() {
        return fuelPct;
    }

    public VehicleState fuelPct(int fuelPct) {
        this.fuelPct = fuelPct;
        return this;
    }

    public double fuelUsedL() {
        return fuelUsedL;
    }

    public VehicleState fuelUsedL(double fuelUsedL) {
        this.fuelUsedL = fuelUsedL;
        return this;
    }

    public long engineMinutes() {
        return engineMinutes;
    }

    public VehicleState engineMinutes(long engineMinutes) {
        this.engineMinutes = engineMinutes;
        return this;
    }

    /** Speed reported with an overspeed event (AVL ID 255); {@code null} for every other record. */
    public Integer overspeedKmh() {
        return overspeedKmh;
    }

    public VehicleState overspeedKmh(Integer overspeedKmh) {
        this.overspeedKmh = overspeedKmh;
        return this;
    }

    /**
     * Harsh-driving event (AVL ID 253): 1 acceleration, 2 braking, 3 cornering; {@code null} for every other record.
     */
    public Integer harshType() {
        return harshType;
    }

    /** The value that goes with {@link #harshType()} (AVL ID 254). */
    public int harshValue() {
        return harshValue;
    }

    public VehicleState harsh(Integer type, int value) {
        this.harshType = type;
        this.harshValue = value;
        return this;
    }

    /**
     * Tracker disconnected from the vehicle's supply (AVL ID 252). {@code null} when the tracker is not configured
     * to send the reading at all.
     */
    public Boolean unplugged() {
        return unplugged;
    }

    public VehicleState unplugged(Boolean unplugged) {
        this.unplugged = unplugged;
        return this;
    }

    @Override
    public String toString() {
        return "VehicleState[" + time + " " + lat + "," + lon + " " + speedKmh + "km/h sats=" + satellites
                + " ign=" + ignition + " moving=" + moving + " odo=" + odometerM + " tag=" + Long.toHexString(driverTag)
                + (overspeedKmh != null ? " overspeed=" + overspeedKmh : "") + "]";
    }
}
