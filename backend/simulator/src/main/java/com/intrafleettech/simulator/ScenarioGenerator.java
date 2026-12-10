package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;

/**
 * Produces the AVL records of a {@link Scenario}. Output depends only on the arguments: the same
 * (scenario, model, route, start, interval, seed) always gives the same records, ordered by strictly increasing
 * time. The first record is always at {@code start}.
 *
 * <p>Timing: periodic records every {@code intervalSeconds} while driving, idling or parked; event records
 * (ignition, movement, driver tag, overspeed) a few seconds after the previous record.
 *
 * <p>Event IDs and priorities: ignition change 239 / priority 1; movement start/stop 240 / priority 0; driver tag
 * presented or swapped 78 / priority 1; overspeed start and end 255 / priority 1; periodic 0 / priority 0.
 */
public final class ScenarioGenerator {

    /** Driver tag presented at ignition on in {@link Scenario#DRIVER_TAGS}. */
    public static final long DRIVER_TAG_A = 0x0100_0000_1A2B_3C01L;
    /** Driver tag presented after the mid-trip stop in {@link Scenario#DRIVER_TAGS}. */
    public static final long DRIVER_TAG_B = 0x0100_0000_1A2B_3C02L;

    /** Nominal cruising speed, km/h. Cruise varies by up to +/-{@link #CRUISE_JITTER_KMH}. */
    public static final int CRUISE_KMH = 80;
    public static final int CRUISE_JITTER_KMH = 4;
    /** Overspeed burst speeds lie in [OVERSPEED_MIN_KMH, OVERSPEED_MAX_KMH]. */
    public static final int OVERSPEED_MIN_KMH = 115;
    public static final int OVERSPEED_MAX_KMH = 125;

    static final Duration FUEL_STOP = Duration.ofMinutes(30);
    static final Duration PARKED = Duration.ofMinutes(10);
    static final Duration DRIVER_CHANGE_STOP = Duration.ofMinutes(5);
    static final Duration OVERSPEED_BURST = Duration.ofMinutes(2);
    static final Duration NO_FIX_STRETCH = Duration.ofMinutes(10);
    static final Duration FUTURE_OFFSET = Duration.ofDays(30);
    static final Duration UNPLUGGED = Duration.ofMinutes(10);
    /** Gap between a record and an event record that follows it. */
    static final long EVENT_GAP_S = 5;
    static final double TANK_LITRES = 600;
    static final double LITRES_PER_KM = 0.33;
    static final double IDLE_LITRES_PER_HOUR = 2.5;
    /** Length of each trip in {@link Scenario#IGNITION_CYCLES} (shortened on routes shorter than 3 trips). */
    static final double SHORT_TRIP_M = 12_000;

    private ScenarioGenerator() {
    }

    /**
     * Records for {@code scenario}, ordered by strictly increasing time.
     *
     * @param intervalSeconds periodic record interval, at least 1
     * @param seed            seeds speed, satellite count and initial odometer/fuel variation
     */
    public static List<AvlRecord> generate(Scenario scenario, TrackerModel model, Route route, Instant start,
                                           int intervalSeconds, long seed) {
        Objects.requireNonNull(scenario, "scenario");
        Sim sim = new Sim(model, route, start, intervalSeconds, seed);
        double length = route.lengthMeters();
        switch (scenario) {
            case NORMAL, DUPLICATES -> normal(sim, length);
            case FUTURE_TIMESTAMP -> {
                normal(sim, length);
                sim.state.time(sim.state.time().plus(FUTURE_OFFSET));
                sim.emit(0, 0);
            }
            case NO_FIX -> {
                // Lose the fix a third of the way along, for 10 minutes of driving.
                long at = Math.round(length / 3 / (CRUISE_KMH / 3.6));
                sim.noFixFromS = at;
                sim.noFixUntilS = at + NO_FIX_STRETCH.toSeconds();
                sim.ignition(true, 0);
                sim.drive(length);
            }
            case OVERSPEED -> {
                long at = Math.round(length / 3 / (CRUISE_KMH / 3.6));
                sim.burstFromS = at;
                sim.burstUntilS = at + OVERSPEED_BURST.toSeconds();
                sim.ignition(true, 0);
                sim.drive(length);
                sim.ignition(false, 0);
            }
            case IGNITION_CYCLES -> {
                double trip = Math.min(SHORT_TRIP_M, length / 3);
                for (int i = 1; i <= 3; i++) {
                    sim.ignition(true, 0);
                    sim.drive(trip * i);
                    sim.ignition(false, 0);
                    sim.idle(PARKED);
                }
            }
            case HARSH_DRIVING -> {
                double cruise = CRUISE_KMH / 3.6;
                sim.harshAtS = new long[] {
                        Math.round(length / 4 / cruise), Math.round(length / 2 / cruise), Math.round(length * 3 / 4 / cruise)};
                sim.ignition(true, 0);
                sim.drive(length);
                sim.ignition(false, 0);
            }
            case POWER_UNPLUG -> {
                sim.state.unplugged(false); // this tracker is configured to send the reading
                sim.ignition(true, 0);
                sim.drive(length / 2);
                sim.ignition(false, 0);
                sim.idle(PARKED);
                sim.unplug(true);
                sim.idle(UNPLUGGED);
                sim.unplug(false);
                sim.idle(PARKED);
                sim.ignition(true, 0);
                sim.drive(length);
                sim.ignition(false, 0);
            }
            case DRIVER_TAGS -> {
                sim.presentTag(DRIVER_TAG_A);
                sim.ignition(true, DRIVER_TAG_A);
                sim.drive(length / 2);
                sim.idle(DRIVER_CHANGE_STOP);
                sim.presentTag(DRIVER_TAG_B);
                sim.drive(length);
                sim.ignition(false, 0);
            }
        }
        return sim.records;
    }

    /**
     * Like {@link #generate}, but chooses the start so that the scenario's last regular record is at {@code end}
     * (the extra record of {@link Scenario#FUTURE_TIMESTAMP} stays 30 days after it).
     */
    public static List<AvlRecord> generateEndingAt(Scenario scenario, TrackerModel model, Route route, Instant end,
                                                   int intervalSeconds, long seed) {
        List<AvlRecord> probe = generate(scenario, model, route, end, intervalSeconds, seed);
        int lastRegular = scenario == Scenario.FUTURE_TIMESTAMP ? probe.size() - 2 : probe.size() - 1;
        long span = probe.get(lastRegular).timestampMillis() - probe.get(0).timestampMillis();
        return generate(scenario, model, route, end.minusMillis(span), intervalSeconds, seed);
    }

    /** Ignition on throughout: drive half-way, 30-minute fuel stop (refuel to ~95 %), drive to the end. */
    private static void normal(Sim sim, double length) {
        sim.state.ignition(true);
        sim.emitPeriodicAtCurrentTime();
        sim.drive(length / 2);
        sim.idle(FUEL_STOP);
        sim.refuel();
        sim.drive(length);
    }

    /**
     * {@code count} consecutive moving records (ignition on, ~80 km/h, valid fix, event 0, priority 0) at
     * {@code intervalSeconds} spacing, starting at the beginning of the route at {@code start}. On reaching the end
     * of the route the vehicle turns round and drives back. Deterministic.
     */
    public static List<AvlRecord> drive(TrackerModel model, Route route, Instant start, int intervalSeconds,
                                        int count) {
        if (count < 0) {
            throw new IllegalArgumentException("count must be >= 0");
        }
        Sim sim = new Sim(model, route, start, intervalSeconds, 0);
        sim.state.ignition(true).moving(true);
        double length = route.lengthMeters();
        double travelled = 0;
        for (int i = 0; i < count; i++) {
            int speed = CRUISE_KMH + sim.random.nextInt(2 * CRUISE_JITTER_KMH + 1) - CRUISE_JITTER_KMH;
            if (i > 0) {
                double delta = speed / 3.6 * intervalSeconds;
                travelled += delta;
                sim.state.time(sim.state.time().plusSeconds(intervalSeconds));
                sim.accumulate(delta, intervalSeconds, true);
            }
            double lap = travelled % (2 * length);
            boolean back = lap > length;
            Route.Point p = route.at(back ? 2 * length - lap : lap);
            double heading = back ? p.headingDeg() + 180 : p.headingDeg();
            sim.state.lat(p.lat()).lon(p.lon()).headingDeg((int) Math.round(heading) % 360)
                    .altitudeM(sim.altitude(back ? 2 * length - lap : lap))
                    .speedKmh(speed).satellites(sim.satellites());
            sim.emit(0, 0);
        }
        return sim.records;
    }

    // ---------------------------------------------------------------------------------------------- simulation

    private static final class Sim {
        final Route route;
        final RecordFactory factory;
        final int interval;
        final Random random;
        final VehicleState state;
        final List<AvlRecord> records = new ArrayList<>();
        Instant lastEmitted;

        double distance;
        double fuelInTank;
        double engineSeconds;
        /** Seconds spent driving so far (the clock for the overspeed burst and no-fix stretch). */
        long drivingS;
        long burstFromS = Long.MAX_VALUE;
        long burstUntilS = Long.MAX_VALUE;
        boolean burstStarted;
        boolean burstEnded;
        long noFixFromS = Long.MAX_VALUE;
        long noFixUntilS = Long.MAX_VALUE;
        /** Driving seconds at which a harsh-driving event is due: acceleration, braking, cornering, in that order. */
        long[] harshAtS = new long[0];
        int harshSent;

        Sim(TrackerModel model, Route route, Instant start, int intervalSeconds, long seed) {
            if (intervalSeconds < 1) {
                throw new IllegalArgumentException("intervalSeconds must be >= 1");
            }
            this.route = Objects.requireNonNull(route, "route");
            this.factory = new RecordFactory(model);
            this.interval = intervalSeconds;
            this.random = new Random(seed);
            long odometer = 150_000_000L + random.nextInt(50_000_000);
            fuelInTank = TANK_LITRES * (0.70 + random.nextInt(20) / 100.0);
            engineSeconds = (200_000 + random.nextInt(100_000)) * 60.0;
            Route.Point p = route.at(0);
            state = new VehicleState()
                    .time(Objects.requireNonNull(start, "start"))
                    .lat(p.lat()).lon(p.lon()).headingDeg((int) Math.round(p.headingDeg()) % 360)
                    .altitudeM(altitude(0))
                    .satellites(satellites())
                    .odometerM(odometer)
                    .fuelUsedL(odometer / 1000.0 * LITRES_PER_KM)
                    .fuelPct(fuelPct())
                    .engineMinutes((long) (engineSeconds / 60));
        }

        int satellites() {
            return 8 + random.nextInt(7);
        }

        int altitude(double d) {
            double f = d / route.lengthMeters();
            return (int) Math.round(1_150 + 300 * Math.cos(Math.PI * f) + 40 * Math.sin(d / 7_000));
        }

        int fuelPct() {
            return (int) Math.round(Math.max(0, fuelInTank) / TANK_LITRES * 100);
        }

        void emit(int eventIoId, int priority) {
            if (lastEmitted != null && !state.time().isAfter(lastEmitted)) {
                throw new IllegalStateException("Record times must increase: " + state.time() + " after " + lastEmitted);
            }
            records.add(factory.record(state, eventIoId, priority));
            lastEmitted = state.time();
        }

        /** The very first record, at the start time. */
        void emitPeriodicAtCurrentTime() {
            emit(0, 0);
        }

        /** Moves the clock forward; at the very start (no record yet) the first record is at {@code start}. */
        void elapse(long seconds) {
            if (!records.isEmpty()) {
                state.time(state.time().plusSeconds(seconds));
            }
        }

        /** Odometers, fuel and engine hours for {@code metres} driven over {@code seconds}. */
        void accumulate(double metres, long seconds, boolean engineRunning) {
            state.odometerM(state.odometerM() + Math.round(metres));
            state.tripOdometerM(state.tripOdometerM() + Math.round(metres));
            if (engineRunning) {
                double litres = metres / 1000 * LITRES_PER_KM + (metres == 0 ? IDLE_LITRES_PER_HOUR * seconds / 3600 : 0);
                fuelInTank -= litres;
                state.fuelUsedL(state.fuelUsedL() + litres);
                state.fuelPct(fuelPct());
                engineSeconds += seconds;
                state.engineMinutes((long) (engineSeconds / 60));
            }
        }

        void ignition(boolean on, long tag) {
            elapse(EVENT_GAP_S);
            accumulate(0, records.isEmpty() ? 0 : EVENT_GAP_S, state.ignition());
            state.ignition(on).moving(false).speedKmh(0).driverTag(tag).satellites(satellites());
            if (on) {
                state.tripOdometerM(0);
            }
            emit(RecordFactory.IO_IGNITION, 1);
        }

        void presentTag(long tag) {
            elapse(EVENT_GAP_S);
            accumulate(0, records.isEmpty() ? 0 : EVENT_GAP_S, state.ignition());
            state.driverTag(tag).satellites(satellites());
            emit(RecordFactory.IO_DRIVER_TAG, 1);
        }

        /** The tracker is unplugged from, or plugged back into, the vehicle's supply. */
        void unplug(boolean unplugged) {
            elapse(EVENT_GAP_S);
            accumulate(0, EVENT_GAP_S, state.ignition());
            state.unplugged(unplugged).speedKmh(0).moving(false).satellites(satellites());
            emit(RecordFactory.IO_UNPLUG, 1);
        }

        void refuel() {
            fuelInTank = TANK_LITRES * 0.95;
            state.fuelPct(fuelPct());
        }

        /** Stationary for {@code duration}, periodic records every interval (ignition unchanged). */
        void idle(Duration duration) {
            long remaining = duration.toSeconds();
            while (remaining > 0) {
                long step = Math.min(interval, remaining);
                remaining -= step;
                elapse(step);
                accumulate(0, step, state.ignition());
                state.speedKmh(0).moving(false).satellites(satellites());
                emit(0, 0);
            }
        }

        /** Drives from the current distance to {@code target} metres along the route, with start/stop events. */
        void drive(double target) {
            target = Math.min(target, route.lengthMeters());
            if (target <= distance) {
                return;
            }
            // Movement start.
            elapse(EVENT_GAP_S);
            accumulate(0, EVENT_GAP_S, true);
            state.moving(true).speedKmh(0).satellites(fixSatellites());
            emit(RecordFactory.IO_MOVEMENT, 0);

            int speed = 0;
            int maxStep = Math.max(5, Math.min(50, interval * 3));
            while (distance < target) {
                long tickStart = drivingS;
                boolean inBurst = tickStart >= burstFromS && tickStart < burstUntilS;
                int cruise = inBurst
                        ? OVERSPEED_MIN_KMH + random.nextInt(OVERSPEED_MAX_KMH - OVERSPEED_MIN_KMH + 1)
                        : CRUISE_KMH + random.nextInt(2 * CRUISE_JITTER_KMH + 1) - CRUISE_JITTER_KMH;
                int next = inBurst ? cruise : Math.min(cruise, speed + maxStep);
                double remaining = target - distance;
                double metres = next / 3.6 * interval;
                if (metres >= remaining) {
                    // Arrive during this tick: report the average speed of the shortened final leg.
                    next = Math.max(5, (int) Math.ceil(remaining * 3.6 / interval));
                    metres = remaining;
                }
                speed = next;
                distance += metres;
                drivingS += interval;
                elapse(interval);
                accumulate(metres, interval, true);
                Route.Point p = route.at(distance);
                state.lat(p.lat()).lon(p.lon()).headingDeg((int) Math.round(p.headingDeg()) % 360)
                        .altitudeM(altitude(distance)).speedKmh(speed).moving(true).satellites(fixSatellites());

                if (inBurst && !burstStarted) {
                    burstStarted = true;
                    state.overspeedKmh(speed);
                    emit(RecordFactory.IO_OVERSPEED, 1);
                    state.overspeedKmh(null);
                } else if (burstStarted && !burstEnded && (!inBurst || distance >= target)) {
                    burstEnded = true;
                    state.overspeedKmh(speed);
                    emit(RecordFactory.IO_OVERSPEED, 1);
                    state.overspeedKmh(null);
                } else if (harshSent < harshAtS.length && tickStart >= harshAtS[harshSent]) {
                    harshSent++;
                    state.harsh(harshSent, 30 + random.nextInt(40)); // 1 acceleration, 2 braking, 3 cornering
                    emit(RecordFactory.IO_HARSH_TYPE, 1);
                    state.harsh(null, 0);
                } else {
                    emit(0, 0);
                }
            }
            // Movement stop.
            elapse(EVENT_GAP_S);
            accumulate(0, EVENT_GAP_S, true);
            state.moving(false).speedKmh(0).satellites(fixSatellites());
            emit(RecordFactory.IO_MOVEMENT, 0);
        }

        private int fixSatellites() {
            int sats = satellites(); // always draw, so the random sequence does not depend on the window
            return drivingS >= noFixFromS && drivingS < noFixUntilS ? 0 : sats;
        }
    }
}
