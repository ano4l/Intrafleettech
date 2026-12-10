package com.intrafleettech.processing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.processing.Outputs.EventKey;
import com.intrafleettech.processing.Outputs.EventRow;
import com.intrafleettech.processing.Outputs.TripRow;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The detectors on their own: positions in, trips and events out (progress.md P3-2 to P3-7). No database, no
 * clock; every case is a handful of hand-made positions.
 */
class EngineTest {

    private static final long T0 = Instant.parse("2026-11-02T06:00:00Z").toEpochMilli();
    private static final double LAT0 = -17.80;
    private static final double LON = 31.05;
    /** Metres per degree of latitude. */
    private static final double M_PER_DEG = 111_195;

    private static final String TAG_A = "01000000AAAA0001";
    private static final String TAG_B = "01000000BBBB0002";

    private Settings settings = Settings.DEFAULTS;
    private final EngineState state = new EngineState();
    /** Trips and events as they would stand in the tables after everything fed so far. */
    private final Map<Long, TripRow> trips = new TreeMap<>();
    private final Map<EventKey, EventRow> events = new TreeMap<>();
    private final List<String> tagsSeen = new ArrayList<>();

    /** A vehicle whose position, odometer and clock move together. */
    private class Vehicle {
        long sec;
        double metres;
        boolean ignition;
        boolean fix = true;
        boolean odometer = true;
        Long can;
        String tag;
        long tenant = 7;
        Long vehicle = 70L;
        boolean sendIgnition = true;

        Pos record(double kmh, boolean moving, int event, Double overspeed, Integer harsh, Boolean unplug) {
            return new Pos(Instant.ofEpochMilli(T0 + sec * 1000), event, tenant, vehicle,
                    fix ? LAT0 + metres / M_PER_DEG : null, fix ? (Double) LON : null, fix ? kmh : 0, fix,
                    sendIgnition ? (Boolean) ignition : null, moving, odometer ? (Long) (1_000_000 + Math.round(metres)) : null,
                    can == null ? null : (Long) (can + Math.round(metres)), tag, overspeed, harsh, harsh == null ? null : 2.5,
                    unplug);
        }

        void send(Pos p) {
            Outputs out = new Outputs();
            Engine.fold(state, p, (tenantId, vehicleId) -> settings, out);
            apply(out);
        }

        /** A record now, standing still. */
        void still() {
            send(record(0, false, 0, null, null, null));
        }

        void ignition(boolean on) {
            ignition = on;
            send(record(0, false, 239, null, null, null));
        }

        void wait(int seconds) {
            sec += seconds;
        }

        /** Drives for {@code seconds} at {@code kmh}, a record every {@code step} seconds. */
        void drive(int seconds, int step, double kmh) {
            for (int done = 0; done < seconds; done += step) {
                sec += step;
                metres += kmh / 3.6 * step;
                send(record(kmh, true, 0, null, null, null));
            }
        }

        /** Stands for {@code seconds}, a record every {@code step} seconds. */
        void stand(int seconds, int step) {
            for (int done = 0; done < seconds; done += step) {
                sec += step;
                still();
            }
        }
    }

    private void apply(Outputs out) {
        out.trips().forEach((start, row) -> {
            if (row == null) {
                trips.remove(start);
            } else {
                trips.put(start, row);
            }
        });
        out.events().forEach((key, row) -> {
            if (row == null) {
                events.remove(key);
            } else {
                events.put(key, row);
            }
        });
        out.tags().keySet().forEach(key -> tagsSeen.add(key.tag()));
    }

    private List<EventRow> events(String type) {
        return events.values().stream().filter(e -> e.type().equals(type)).toList();
    }

    private static long at(long sec) {
        return T0 + sec * 1000;
    }

    // ------------------------------------------------------------------------------------------------- trips

    @Test
    void aTripRunsFromFirstMovementToIgnitionOff() {
        Vehicle v = new Vehicle();
        v.ignition(true);                 // 0 s: ignition on, standing
        v.stand(60, 30);                  // warming up: not part of the trip
        v.drive(600, 30, 72);             // 12 km
        v.wait(5);
        v.ignition(false);                // 665 s

        assertThat(trips).hasSize(1);
        TripRow trip = trips.values().iterator().next();
        assertThat(trip.status()).isEqualTo("CLOSED");
        assertThat(trip.startMs()).as("the first moving record").isEqualTo(at(90));
        assertThat(trip.endMs()).isEqualTo(at(665));
        assertThat(trip.distanceSource()).isEqualTo("ODOMETER");
        assertThat(trip.distanceM()).isEqualTo(11_400); // odometer at the first moving record to the last
        assertThat(trip.maxSpeedKmh()).isEqualTo(72);
        assertThat(trip.idleS()).as("it was moving at the last record before ignition off").isZero();
        assertThat(trip.startLat()).isCloseTo(LAT0 + 600 / M_PER_DEG, within(1e-9));
        assertThat(trip.endLat()).isCloseTo(LAT0 + 12_000 / M_PER_DEG, within(1e-9));
    }

    @Test
    void aTripInProgressIsShownOpenAndGrows() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(120, 30, 60);
        assertThat(trips.values()).singleElement().satisfies(trip -> {
            assertThat(trip.status()).isEqualTo("OPEN");
            assertThat(trip.endMs()).isEqualTo(at(120));
        });
        v.drive(120, 30, 60);
        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.endMs()).isEqualTo(at(240)));
    }

    @Test
    void aShortHopIsDiscarded() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(60, 10, 18);              // 300 m in a minute
        v.ignition(false);
        assertThat(trips).as("under 500 m").isEmpty();

        // Long enough in distance but over in four minutes: still discarded.
        v.wait(900);
        v.ignition(true);
        v.drive(240, 30, 60);
        v.ignition(false);
        assertThat(trips).as("under 300 s").isEmpty();
    }

    @Test
    void aLongHaulWithAFuelStopIsOneTripWithIdleTime() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(3_600, 60, 80);
        v.stand(1_800, 60);               // ignition stays on at the pump
        v.drive(3_600, 60, 80);
        v.ignition(false);

        assertThat(trips.values()).singleElement().satisfies(trip -> {
            assertThat(trip.distanceM()).isEqualTo(158_667); // 2 h at 80 km/h less the first minute
            assertThat(trip.idleS()).isEqualTo(1_800);
            assertThat(trip.status()).isEqualTo("CLOSED");
        });
    }

    @Test
    void anIgnitionFlickerDoesNotSplitTheTrip() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(600, 30, 60);
        v.ignition(false);                // stalls
        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.status()).isEqualTo("CLOSED"));
        v.wait(120);
        v.ignition(true);                 // two minutes later: the same trip
        v.drive(600, 30, 60);
        v.ignition(false);

        assertThat(trips.values()).singleElement().satisfies(trip -> {
            assertThat(trip.startMs()).isEqualTo(at(30));
            assertThat(trip.endMs()).isEqualTo(at(1_320));
            assertThat(trip.distanceM()).isEqualTo(19_500);
            assertThat(trip.idleS()).as("the two minutes with ignition off are a pause; the 30 s standing "
                    + "after ignition came back are idling").isEqualTo(30);
        });

        // Off for ten minutes is the end: what follows is a new trip.
        v.stand(600, 300);
        v.ignition(true);
        v.drive(600, 30, 60);
        assertThat(trips).hasSize(2);
    }

    @Test
    void silenceEndsTheTripAtTheLastRecordBeforeIt() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(900, 30, 60);
        long lastBefore = at(v.sec);
        v.wait(7_200);                    // two hours without coverage, nothing stored for them
        v.drive(900, 30, 60);
        v.ignition(false);

        assertThat(trips).hasSize(2);
        List<TripRow> rows = List.copyOf(trips.values());
        assertThat(rows.get(0).status()).isEqualTo("CLOSED");
        assertThat(rows.get(0).endMs()).isEqualTo(lastBefore);
        assertThat(rows.get(1).startMs()).isEqualTo(at(900 + 7_200 + 30));
    }

    @Test
    void distancePrefersEngineMileageThenOdometerThenFixes() {
        Vehicle v = new Vehicle();
        v.can = 5_000_000L;
        v.ignition(true);
        v.drive(600, 30, 60);
        v.ignition(false);
        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.distanceSource()).isEqualTo("CAN"));

        trips.clear();
        Vehicle gpsOnly = new Vehicle();
        gpsOnly.sec = 100_000;
        gpsOnly.odometer = false;
        gpsOnly.ignition(true);
        gpsOnly.drive(600, 30, 60);
        gpsOnly.ignition(false);
        assertThat(trips.values()).singleElement().satisfies(trip -> {
            assertThat(trip.distanceSource()).isEqualTo("GPS");
            assertThat((double) trip.distanceM()).isCloseTo(9_500, within(15.0));
        });
    }

    @Test
    void aGpsJumpAddsNoDistance() {
        Vehicle v = new Vehicle();
        v.odometer = false;
        v.ignition(true);
        v.drive(300, 30, 60);
        // One fix 40 km away, 30 s later: 4,800 km/h.
        v.sec += 30;
        v.send(new Pos(Instant.ofEpochMilli(at(v.sec)), 0, v.tenant, v.vehicle, LAT0 + 40_000 / M_PER_DEG, LON, 60, true,
                true, true, null, null, null, null, null, null, null));
        v.drive(300, 30, 60);
        v.ignition(false);

        assertThat(trips.values()).singleElement().satisfies(trip ->
                assertThat((double) trip.distanceM()).as("the jump there and back is not driven distance")
                        .isCloseTo(10_000, within(600.0)));
    }

    @Test
    void recordsWithoutAFixCountForTimeNotForDistance() {
        Vehicle v = new Vehicle();
        v.odometer = false;
        v.ignition(true);
        v.drive(300, 30, 60);             // 5 km
        v.fix = false;
        v.drive(300, 30, 60);             // in a tunnel: the vehicle moves, the tracker sees nothing
        v.fix = true;
        v.drive(300, 30, 60);
        v.ignition(false);

        assertThat(trips.values()).singleElement().satisfies(trip -> {
            assertThat(trip.endMs() - trip.startMs()).isEqualTo(870_000);
            // The straight line across the gap is counted once the fix is back, as one step.
            assertThat((double) trip.distanceM()).isCloseTo(14_500, within(20.0));
        });
    }

    // --------------------------------------------------------------------------------------------- overspeed

    @Test
    void twoRecordsOverTheLimitOpenAnEventThatStartsAtTheFirst() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(120, 30, 80);
        v.drive(30, 30, 118);             // one record over the limit: not yet an event
        assertThat(events(Engine.OVERSPEED)).isEmpty();
        long first = at(v.sec);
        v.drive(90, 30, 124);
        assertThat(events(Engine.OVERSPEED)).singleElement().satisfies(event -> {
            assertThat(event.startMs()).isEqualTo(first);
            assertThat(event.endMs()).as("still going").isNull();
        });
        v.drive(30, 30, 98);              // between 97 % of the limit and the limit: not over yet
        assertThat(events(Engine.OVERSPEED).getFirst().endMs()).isNull();
        v.drive(30, 30, 90);

        assertThat(events(Engine.OVERSPEED)).singleElement().satisfies(event -> {
            assertThat(event.endMs()).isEqualTo(at(v.sec));
            assertThat(event.payload()).containsEntry("limitKmh", 100).containsEntry("maxSpeedKmh", 124.0)
                    .containsEntry("durationS", 150L);
        });
    }

    @Test
    void aSingleSpikeIsNotAnOverspeed() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(120, 30, 80);
        v.drive(30, 30, 130);
        v.drive(120, 30, 80);
        assertThat(events(Engine.OVERSPEED)).isEmpty();
    }

    @Test
    void theVehiclesOwnLimitIsUsed() {
        settings = Settings.DEFAULTS.withSpeedLimit(60);
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(300, 30, 80);
        v.ignition(false);
        assertThat(events(Engine.OVERSPEED)).singleElement().satisfies(event ->
                assertThat(event.payload()).containsEntry("limitKmh", 60));
    }

    @Test
    void theTrackersOwnOverspeedIsFoldedIntoTheServersEvent() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(120, 30, 80);
        // The tracker's event record at the start of the burst, then the burst, then its event record at the end.
        v.sec += 30;
        v.metres += 1_000;
        long start = at(v.sec);
        v.send(v.record(121, true, 255, 121.0, null, null));
        v.drive(90, 30, 122);
        v.sec += 30;
        v.metres += 700;
        long end = at(v.sec);
        v.send(v.record(84, true, 255, 84.0, null, null));
        v.drive(120, 30, 80);

        assertThat(events(Engine.OVERSPEED)).singleElement().satisfies(event -> {
            assertThat(event.startMs()).isEqualTo(start);
            assertThat(event.endMs()).isEqualTo(end);
            assertThat(event.mergedIntoMs()).isNull();
            assertThat(event.payload()).containsKey("deviceReported");
            @SuppressWarnings("unchecked")
            Map<String, Object> reported = (Map<String, Object>) event.payload().get("deviceReported");
            assertThat(reported).containsEntry("startSpeedKmh", 121.0).containsEntry("endSpeedKmh", 84.0);
        });
        assertThat(events(Engine.DEVICE_OVERSPEED)).singleElement().satisfies(event -> {
            assertThat(event.startMs()).isEqualTo(start);
            assertThat(event.endMs()).isEqualTo(end);
            assertThat(event.mergedIntoMs()).as("shown as part of the server's event").isEqualTo(start);
        });
    }

    @Test
    void aTrackerOverspeedTheServerDidNotSeeStandsOnItsOwn() {
        // The tracker's limit is 80, the server's 100.
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(120, 30, 70);
        v.sec += 30;
        v.send(v.record(88, true, 255, 88.0, null, null));
        v.drive(90, 30, 90);
        v.sec += 30;
        v.send(v.record(75, true, 255, 75.0, null, null));

        assertThat(events(Engine.OVERSPEED)).isEmpty();
        assertThat(events(Engine.DEVICE_OVERSPEED)).singleElement().satisfies(event -> {
            assertThat(event.mergedIntoMs()).isNull();
            assertThat(event.endMs()).isNotNull();
        });
    }

    @Test
    void anOverspeedLeftOpenIsClosedAtIgnitionOff() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(60, 30, 80);
        v.sec += 30;
        v.send(v.record(120, true, 255, 120.0, null, null)); // the end event never arrives
        v.drive(60, 30, 80);
        v.ignition(false);
        assertThat(events(Engine.DEVICE_OVERSPEED)).singleElement().satisfies(event ->
                assertThat(event.endMs()).isEqualTo(at(v.sec)));
    }

    // ------------------------------------------------------------------------------------------- driver tags

    @Test
    void theTripsDriverIsTheLastTagSeen() {
        Vehicle v = new Vehicle();
        v.tag = TAG_A;                    // presented before ignition on
        v.still();
        v.ignition(true);
        v.tag = null;                     // this tracker sends the tag only when it changes
        v.drive(600, 30, 60);
        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.driverTag()).isEqualTo(TAG_A));

        v.stand(120, 60);
        v.tag = TAG_B;                    // driver change at a stop, ignition on
        v.still();
        v.tag = null;
        v.drive(600, 30, 60);
        v.ignition(false);

        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.driverTag()).isEqualTo(TAG_B));
        assertThat(tagsSeen).containsExactly(TAG_A, TAG_B);
        assertThat(events(Engine.UNKNOWN_TAG)).hasSize(2).allSatisfy(event -> assertThat(event.onlyIfTagUnknown()).isTrue());
    }

    @Test
    void theTagIsForgottenAtIgnitionOff() {
        Vehicle v = new Vehicle();
        v.tag = TAG_A;
        v.ignition(true);
        v.tag = null;
        v.drive(600, 30, 60);
        v.ignition(false);
        v.stand(900, 300);
        v.ignition(true);                 // the next driver presents nothing
        v.drive(600, 30, 60);
        v.ignition(false);

        List<TripRow> rows = List.copyOf(trips.values());
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).driverTag()).isEqualTo(TAG_A);
        assertThat(rows.get(1).driverTag()).isNull();
    }

    @Test
    void aTagSentOnEveryRecordIsOnePresentation() {
        Vehicle v = new Vehicle();
        v.tag = TAG_A;                    // this tracker repeats the tag while the key is in
        v.ignition(true);
        v.drive(600, 30, 60);
        assertThat(tagsSeen).containsExactly(TAG_A);
        assertThat(events(Engine.UNKNOWN_TAG)).hasSize(1);
        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.driverTag()).isEqualTo(TAG_A));
    }

    @Test
    void aTripWithoutATagIsReportedWhenTheVehicleRequiresOne() {
        settings = Settings.DEFAULTS.withRequiresDriverTag(true);
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(600, 30, 60);
        assertThat(events(Engine.NO_DRIVER_TAG)).as("not while the trip is running").isEmpty();
        v.ignition(false);
        assertThat(events(Engine.NO_DRIVER_TAG)).singleElement().satisfies(event ->
                assertThat(event.startMs()).isEqualTo(trips.values().iterator().next().startMs()));

        // The trip resumes and the driver presents a tag after all: the report goes away.
        v.wait(60);
        v.tag = TAG_A;
        v.ignition(true);
        v.drive(300, 30, 60);
        v.ignition(false);
        assertThat(events(Engine.NO_DRIVER_TAG)).isEmpty();
        assertThat(trips).hasSize(1);
    }

    // -------------------------------------------------------------------------------- harsh driving, power

    @Test
    void harshDrivingAndPowerUnplugBecomeEvents() {
        Vehicle v = new Vehicle();
        v.ignition(true);
        v.drive(60, 30, 60);
        v.sec += 5;
        v.send(v.record(60, true, 253, null, 1, null));
        v.sec += 5;
        v.send(v.record(40, true, 253, null, 2, null));
        v.sec += 5;
        v.send(v.record(40, true, 253, null, 3, null));
        assertThat(events(Engine.HARSH_ACCELERATION)).hasSize(1);
        assertThat(events(Engine.HARSH_BRAKING)).singleElement().satisfies(event -> {
            assertThat(event.endMs()).isEqualTo(event.startMs());
            assertThat(event.payload()).containsEntry("value", 2.5);
        });
        assertThat(events(Engine.HARSH_CORNERING)).hasSize(1);

        v.sec += 30;
        v.send(v.record(0, false, 252, null, null, true));
        assertThat(events(Engine.POWER_UNPLUG)).singleElement().satisfies(event -> assertThat(event.endMs()).isNull());
        v.sec += 30;
        v.send(v.record(0, false, 0, null, null, true)); // still unplugged: the same event
        v.sec += 30;
        v.send(v.record(0, false, 252, null, null, false));
        assertThat(events(Engine.POWER_UNPLUG)).singleElement().satisfies(event ->
                assertThat(event.endMs() - event.startMs()).isEqualTo(60_000));
    }

    // ------------------------------------------------------------------------------------------------ status

    @Test
    void statusFollowsTheLatestRecord() {
        Vehicle v = new Vehicle();
        v.still();
        assertThat(state.status).isEqualTo(Engine.PARKED);
        v.wait(10);
        v.ignition(true);
        assertThat(state.status).isEqualTo(Engine.IDLING);
        v.drive(60, 30, 50);
        assertThat(state.status).isEqualTo(Engine.MOVING);
        assertThat(state.statusSince).isEqualTo(at(40));
        v.stand(60, 30);
        assertThat(state.status).isEqualTo(Engine.IDLING);

        v.fix = false;
        v.stand(600, 60);
        assertThat(state.status).as("nine minutes since the first record without a fix").isEqualTo(Engine.IDLING);
        v.stand(60, 60);
        assertThat(state.status).as("ten minutes").isEqualTo(Engine.NO_GPS);
        v.fix = true;
        v.wait(30);
        v.ignition(false);
        assertThat(state.status).isEqualTo(Engine.PARKED);
    }

    @Test
    void movementStandsInForIgnitionWhenTheWireIsNotConnected() {
        // AUTO: this tracker has never delivered the ignition reading.
        Vehicle v = new Vehicle();
        v.sendIgnition = false;
        v.still();
        v.drive(600, 30, 60);
        v.stand(600, 60);                 // stopped for ten minutes: the trip is over
        v.drive(600, 30, 60);
        assertThat(trips).hasSize(2);
        assertThat(List.copyOf(trips.values()).get(0).status()).isEqualTo("CLOSED");
    }

    @Test
    void staffCanTellTheEngineNotToBelieveAStuckIgnitionReading() {
        // MOVEMENT: the reading is there but always "off".
        settings = Settings.DEFAULTS.withIgnitionSource(Settings.IgnitionSource.MOVEMENT);
        Vehicle stuck = new Vehicle();
        stuck.still();
        for (int i = 0; i < 20; i++) {
            stuck.sec += 30;
            stuck.metres += 500;
            stuck.send(new Pos(Instant.ofEpochMilli(at(stuck.sec)), 0, 7, 70L, LAT0 + stuck.metres / M_PER_DEG, LON, 60,
                    true, false, true, 1_000_000 + Math.round(stuck.metres), null, null, null, null, null, null));
        }
        assertThat(trips.values()).singleElement().satisfies(trip -> assertThat(trip.status()).isEqualTo("OPEN"));
    }

    // ------------------------------------------------------------------------------------------- ownership

    @Test
    void nothingDerivedCrossesAChangeOfOwner() {
        Vehicle v = new Vehicle();
        v.tag = TAG_A;
        v.ignition(true);
        v.drive(600, 30, 120);            // a trip and an overspeed, both running
        long lastOfOld = at(v.sec);
        v.tenant = 8;                     // from here the positions belong to another client
        v.vehicle = 80L;
        v.drive(600, 30, 120);

        List<TripRow> rows = List.copyOf(trips.values());
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).tenantId()).isEqualTo(7);
        assertThat(rows.get(0).status()).isEqualTo("CLOSED");
        assertThat(rows.get(0).endMs()).isEqualTo(lastOfOld);
        assertThat(rows.get(1).tenantId()).isEqualTo(8);
        assertThat(rows.get(1).vehicleId()).isEqualTo(80L);
        assertThat(rows.get(1).startMs()).isEqualTo(lastOfOld + 30_000);
        assertThat(rows.get(1).driverTag()).as("the old client's driver is not carried over... the tag is sent again")
                .isEqualTo(TAG_A);

        List<EventRow> overspeeds = events(Engine.OVERSPEED);
        assertThat(overspeeds).hasSize(2);
        assertThat(overspeeds.get(0).tenantId()).isEqualTo(7);
        assertThat(overspeeds.get(0).endMs()).isEqualTo(lastOfOld);
        assertThat(overspeeds.get(1).tenantId()).isEqualTo(8);
    }

    // ---------------------------------------------------------------------------------------------- the state

    /** The state must hold everything: storing and reading it back between any two positions changes nothing. */
    @Test
    void theStateSurvivesBeingStoredAfterEveryPosition() throws Exception {
        ObjectMapper json = new ObjectMapper();
        List<Pos> journey = new ArrayList<>();
        Vehicle recorder = new Vehicle() {
            @Override
            void send(Pos p) {
                journey.add(p);
            }
        };
        recorder.tag = TAG_A;
        recorder.ignition(true);
        recorder.tag = null;
        recorder.drive(600, 30, 80);
        recorder.sec += 30;
        recorder.send(recorder.record(120, true, 255, 120.0, null, null));
        recorder.drive(120, 30, 125);
        recorder.sec += 30;
        recorder.send(recorder.record(85, true, 255, 85.0, null, null));
        recorder.ignition(false);
        recorder.wait(100);
        recorder.ignition(true);
        recorder.fix = false;
        recorder.drive(900, 60, 60);
        recorder.fix = true;
        recorder.sec += 10;
        recorder.send(recorder.record(0, false, 252, null, null, true));
        recorder.drive(600, 30, 60);
        recorder.ignition(false);
        recorder.stand(1_200, 300);
        recorder.ignition(true);
        recorder.drive(60, 10, 20);
        recorder.ignition(false);

        EngineState straight = new EngineState();
        Outputs straightOut = new Outputs();
        EngineState stored = new EngineState();
        Outputs storedOut = new Outputs();
        for (Pos p : journey) {
            Engine.fold(straight, p, (t, vehicle) -> settings, straightOut);
            stored = json.readValue(json.writeValueAsString(stored), EngineState.class);
            Engine.fold(stored, p, (t, vehicle) -> settings, storedOut);
        }
        assertThat(storedOut.trips()).isEqualTo(straightOut.trips());
        assertThat(storedOut.events()).isEqualTo(straightOut.events());
        assertThat(json.writeValueAsString(stored)).isEqualTo(json.writeValueAsString(straight));
        assertThat(straightOut.trips().values().stream().filter(java.util.Objects::nonNull)).hasSize(1);
    }
}
