package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.IoElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ScenarioGeneratorTest {

    private static final Instant START = Instant.parse("2026-02-02T04:00:00Z");
    private static final Route ROUTE = Route.classpath("harare-beitbridge");

    private static List<AvlRecord> gen(Scenario scenario, TrackerModel model, long seed) {
        return ScenarioGenerator.generate(scenario, model, ROUTE, START, 30, seed);
    }

    private static long io(AvlRecord r, int id) {
        return r.ioElement(id).map(IoElement::unsignedValue).orElse(-1L);
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void deterministicAndStrictlyIncreasing(Scenario scenario) {
        List<AvlRecord> a = gen(scenario, TrackerModel.FMC150, 42);
        List<AvlRecord> b = gen(scenario, TrackerModel.FMC150, 42);
        List<AvlRecord> other = gen(scenario, TrackerModel.FMC150, 43);

        assertThat(a).isEqualTo(b);
        assertThat(a).isNotEqualTo(other);
        assertThat(a.get(0).timestamp()).isEqualTo(START);
        assertThat(a.size()).isGreaterThan(20);
        for (int i = 1; i < a.size(); i++) {
            assertThat(a.get(i).timestampMillis()).as("record %d", i).isGreaterThan(a.get(i - 1).timestampMillis());
        }
        // Odometer never goes backwards.
        for (int i = 1; i < a.size(); i++) {
            assertThat(io(a.get(i), 16)).isGreaterThanOrEqualTo(io(a.get(i - 1), 16));
        }
        assertThat(a).allSatisfy(r -> assertThat(r.speed()).isLessThanOrEqualTo(ScenarioGenerator.OVERSPEED_MAX_KMH));
    }

    @Test
    void normalDrivesTheRouteWithAFuelStopAndIgnitionOnThroughout() {
        List<AvlRecord> records = gen(Scenario.NORMAL, TrackerModel.FMC150, 1);

        assertThat(records).allSatisfy(r -> assertThat(io(r, 239)).isEqualTo(1));
        double moving = records.stream().filter(r -> io(r, 240) == 1 && r.speed() > 60)
                .mapToInt(AvlRecord::speed).average().orElseThrow();
        assertThat(moving).isBetween(76.0, 84.0);
        // Longest run of stationary records spans about 30 minutes, with fuel going up afterwards.
        long longestStop = 0;
        int stopStart = -1;
        for (int i = 0; i < records.size(); i++) {
            boolean stopped = io(records.get(i), 240) == 0;
            if (stopped && stopStart < 0) {
                stopStart = i;
            } else if (!stopped && stopStart >= 0) {
                longestStop = Math.max(longestStop, records.get(i - 1).timestampMillis() - records.get(stopStart).timestampMillis());
                stopStart = -1;
            }
        }
        assertThat(Duration.ofMillis(longestStop)).isBetween(Duration.ofMinutes(29), Duration.ofMinutes(31));
        AvlRecord first = records.get(0);
        AvlRecord last = records.get(records.size() - 1);
        assertThat(io(last, 16) - io(first, 16)).isBetween((long) (ROUTE.lengthMeters() - 1_000), (long) (ROUTE.lengthMeters() + 1_000));
        Route.Point end = ROUTE.at(ROUTE.lengthMeters());
        assertThat(last.latitudeDegrees()).isCloseTo(end.lat(), org.assertj.core.api.Assertions.within(1e-6));
        assertThat(last.longitudeDegrees()).isCloseTo(end.lon(), org.assertj.core.api.Assertions.within(1e-6));
    }

    @Test
    void ignitionCyclesHaveThreeTripsAndTenMinuteParks() {
        List<AvlRecord> records = gen(Scenario.IGNITION_CYCLES, TrackerModel.FMC920, 1);

        List<AvlRecord> ignitionEvents = records.stream().filter(r -> r.eventIoId() == 239).toList();
        assertThat(ignitionEvents).extracting(r -> io(r, 239)).containsExactly(1L, 0L, 1L, 0L, 1L, 0L);
        assertThat(ignitionEvents).allSatisfy(r -> assertThat(r.priority()).isEqualTo(1));
        // After each ignition off: ~10 minutes of parked records with ignition off.
        for (int k = 1; k < ignitionEvents.size(); k += 2) {
            AvlRecord off = ignitionEvents.get(k);
            int index = records.indexOf(off);
            AvlRecord lastParked = off;
            for (int i = index + 1; i < records.size() && records.get(i).eventIoId() != 239; i++) {
                assertThat(io(records.get(i), 239)).isZero();
                assertThat(records.get(i).speed()).isZero();
                lastParked = records.get(i);
            }
            assertThat(Duration.ofMillis(lastParked.timestampMillis() - off.timestampMillis()))
                    .isBetween(Duration.ofMinutes(10), Duration.ofMinutes(11));
        }
        // Trip odometer restarts at each ignition on.
        assertThat(ignitionEvents.stream().filter(r -> io(r, 239) == 1)).allSatisfy(r -> assertThat(io(r, 199)).isZero());
    }

    @Test
    void overspeedHasExactlyTwoEventRecords() {
        List<AvlRecord> records = gen(Scenario.OVERSPEED, TrackerModel.FMC150, 9);

        List<AvlRecord> events = records.stream().filter(r -> r.eventIoId() == 255).toList();
        assertThat(events).hasSize(2);
        assertThat(events).allSatisfy(r -> {
            assertThat(r.priority()).isEqualTo(1);
            assertThat(r.ioElement(255)).isPresent();
        });
        AvlRecord start = events.get(0);
        assertThat(start.speed()).isBetween(115, 125);
        assertThat(io(start, 255)).isEqualTo(start.speed());
        AvlRecord end = events.get(1);
        assertThat(end.speed()).isLessThan(100);
        assertThat(Duration.ofMillis(end.timestampMillis() - start.timestampMillis()))
                .isBetween(Duration.ofMinutes(2), Duration.ofMinutes(3));
        // Only the two event records carry AVL 255; the burst records in between are fast.
        assertThat(records.stream().filter(r -> r.ioElement(255).isPresent())).hasSize(2);
        int s = records.indexOf(start);
        int e = records.indexOf(end);
        assertThat(records.subList(s, e)).allSatisfy(r -> assertThat(r.speed()).isBetween(115, 125));
    }

    @Test
    void driverTagsPresentsASwapsToBAndRemovesAtIgnitionOff() {
        List<AvlRecord> records = gen(Scenario.DRIVER_TAGS, TrackerModel.FMC150, 5);

        int firstA = indexOfTag(records, ScenarioGenerator.DRIVER_TAG_A);
        int firstB = indexOfTag(records, ScenarioGenerator.DRIVER_TAG_B);
        assertThat(firstA).isZero();
        assertThat(firstB).isGreaterThan(firstA);
        assertThat(records.get(firstB).eventIoId()).isEqualTo(78);
        // Tag B is presented while stopped.
        assertThat(records.get(firstB).speed()).isZero();
        assertThat(io(records.get(firstB), 239)).isEqualTo(1);
        // Ignition on happens with tag A.
        AvlRecord ignitionOn = records.stream().filter(r -> r.eventIoId() == 239 && io(r, 239) == 1).findFirst().orElseThrow();
        assertThat(io(ignitionOn, 78)).isEqualTo(ScenarioGenerator.DRIVER_TAG_A);
        // Removal: the final ignition-off record carries no tag.
        AvlRecord last = records.get(records.size() - 1);
        assertThat(last.eventIoId()).isEqualTo(239);
        assertThat(io(last, 239)).isZero();
        assertThat(last.ioElement(78)).isEmpty();
        // Between A and B every record has A; after B (until removal) every record has B.
        assertThat(records.subList(firstA, firstB)).allSatisfy(r -> assertThat(io(r, 78)).isEqualTo(ScenarioGenerator.DRIVER_TAG_A));
        assertThat(records.subList(firstB, records.size() - 1)).allSatisfy(r -> assertThat(io(r, 78)).isEqualTo(ScenarioGenerator.DRIVER_TAG_B));

        // FMC920 does not report tags at all.
        assertThat(gen(Scenario.DRIVER_TAGS, TrackerModel.FMC920, 5)).allSatisfy(r -> assertThat(r.ioElement(78)).isEmpty());
    }

    private static int indexOfTag(List<AvlRecord> records, long tag) {
        for (int i = 0; i < records.size(); i++) {
            Optional<IoElement> element = records.get(i).ioElement(78);
            if (element.isPresent() && element.get().unsignedValue() == tag) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void noFixHasATenMinuteStretchWithoutPosition() {
        List<AvlRecord> records = gen(Scenario.NO_FIX, TrackerModel.FMC920, 2);

        List<AvlRecord> noFix = records.stream().filter(r -> r.satellites() == 0).toList();
        assertThat(noFix).isNotEmpty().allSatisfy(r -> {
            assertThat(r.latitude()).isZero();
            assertThat(r.longitude()).isZero();
            assertThat(r.speed()).isZero();
            assertThat(io(r, 69)).isEqualTo(2);
            assertThat(io(r, 240)).isEqualTo(1);
        });
        // Contiguous stretch of about 10 minutes.
        int first = records.indexOf(noFix.get(0));
        int last = records.indexOf(noFix.get(noFix.size() - 1));
        assertThat(last - first + 1).isEqualTo(noFix.size());
        assertThat(noFix.size() * 30).isBetween(570, 630);
        assertThat(records.get(first - 1).hasFix()).isTrue();
        assertThat(records.get(last + 1).hasFix()).isTrue();
    }

    @Test
    void futureTimestampAddsOneRecordThirtyDaysAhead() {
        List<AvlRecord> normal = gen(Scenario.NORMAL, TrackerModel.FMC150, 4);
        List<AvlRecord> future = gen(Scenario.FUTURE_TIMESTAMP, TrackerModel.FMC150, 4);

        assertThat(future).hasSize(normal.size() + 1);
        assertThat(future.subList(0, normal.size())).isEqualTo(normal);
        AvlRecord extra = future.get(future.size() - 1);
        assertThat(extra.timestamp()).isEqualTo(normal.get(normal.size() - 1).timestamp().plus(Duration.ofDays(30)));
    }

    @Test
    void duplicatesScenarioHasNormalRecords() {
        assertThat(gen(Scenario.DUPLICATES, TrackerModel.FMC150, 4)).isEqualTo(gen(Scenario.NORMAL, TrackerModel.FMC150, 4));
    }

    @Test
    void generateEndingAtEndsAtTheGivenInstant() {
        Instant end = Instant.parse("2026-06-01T12:00:00Z");
        List<AvlRecord> records = ScenarioGenerator.generateEndingAt(Scenario.FUTURE_TIMESTAMP, TrackerModel.FMC150,
                Route.classpath("harare-mutare"), end, 30, 8);
        assertThat(records.get(records.size() - 2).timestamp()).isEqualTo(end);
        assertThat(records.get(records.size() - 1).timestamp()).isEqualTo(end.plus(Duration.ofDays(30)));
    }

    @Test
    void driveProducesConsecutiveMovingRecords() {
        Route route = Route.classpath("harare-mutare");
        List<AvlRecord> records = ScenarioGenerator.drive(TrackerModel.FMC150, route, START, 10, 500);

        assertThat(records).hasSize(500);
        assertThat(ScenarioGenerator.drive(TrackerModel.FMC150, route, START, 10, 500)).isEqualTo(records);
        for (int i = 0; i < records.size(); i++) {
            AvlRecord r = records.get(i);
            assertThat(r.timestamp()).isEqualTo(START.plusSeconds(10L * i));
            assertThat(r.hasFix()).isTrue();
            assertThat(r.speed()).isBetween(76, 84);
            assertThat(r.eventIoId()).isZero();
            assertThat(io(r, 240)).isEqualTo(1);
            assertThat(io(r, 239)).isEqualTo(1);
        }
        assertThat(records.get(1).latitudeDegrees()).isNotEqualTo(records.get(0).latitudeDegrees());
    }
}
