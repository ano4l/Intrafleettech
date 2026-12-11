package com.intrafleettech.processing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.processing.Outputs.VisitKey;
import com.intrafleettech.processing.Outputs.VisitRow;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** Stays at sites as the engine derives them (progress.md Phase 8, item 4): pure, no database. */
class EngineSitesTest {

    private static final long T0 = Instant.parse("2026-03-02T06:00:00Z").toEpochMilli();
    private static final double LAT = -17.80;
    private static final double LON = 31.05;
    private static final double M = 1 / Zone.M_PER_DEG;
    /** Well away from the depot. */
    private static final double FAR = LAT + 2_000 * M;
    /** 15 m outside the depot's 200 m: neither inside nor clear of it. */
    private static final double AT_THE_FENCE = LAT + 215 * M;

    private List<Zone> zones = List.of(Zone.circle(1, LAT, LON, 200, 0, null));
    private EngineState state = new EngineState();
    /** Visits as they would stand in the table after everything fed so far. */
    private final Map<VisitKey, VisitRow> visits = new TreeMap<>();

    private static long at(long sec) {
        return T0 + sec * 1000;
    }

    private static Pos fix(long sec, long tenant, double lat) {
        return new Pos(Instant.ofEpochMilli(at(sec)), 0, tenant, 70L, lat, LON, 20, true, true, true, null, null, null,
                null, null, null, null);
    }

    private static Pos noFix(long sec) {
        return new Pos(Instant.ofEpochMilli(at(sec)), 0, 7, 70L, null, null, 0, false, true, false, null, null, null,
                null, null, null, null);
    }

    private void send(Pos p) {
        Outputs out = new Outputs();
        Engine.fold(state, p, (tenant, vehicle) -> Settings.DEFAULTS.withZones(zones), out);
        apply(out);
    }

    private void apply(Outputs out) {
        out.visits().forEach((key, row) -> {
            if (row == null) {
                visits.remove(key);
            } else {
                visits.put(key, row);
            }
        });
    }

    private void send(long sec, double lat) {
        send(fix(sec, 7, lat));
    }

    private VisitRow only() {
        assertThat(visits).hasSize(1);
        return visits.values().iterator().next();
    }

    @Test
    void twoFixesInsideStartAStayAtTheFirst() {
        send(0, FAR);
        send(30, LAT);
        assertThat(visits).as("one fix inside is not yet a stay").isEmpty();
        send(60, LAT);
        assertThat(only()).isEqualTo(new VisitRow(7, 70L, 1, at(30), null));
    }

    @Test
    void oneStrayFixInsideStartsNothing() {
        send(0, FAR);
        send(30, LAT);
        send(60, FAR);
        send(90, FAR);
        assertThat(visits).isEmpty();
        // A later fix inside starts the count again: it is not the second of two.
        send(120, LAT);
        assertThat(visits).isEmpty();
    }

    @Test
    void aStayEndsAtTheFirstOfTwoFixesClearOfTheSite() {
        send(0, LAT);
        send(30, LAT);
        send(600, FAR);
        assertThat(only().exitMs()).as("one fix outside is not yet the end").isNull();
        send(630, FAR);
        assertThat(only()).isEqualTo(new VisitRow(7, 70L, 1, at(0), at(600)));
    }

    @Test
    void oneStrayFixOutsideDoesNotEndAStay() {
        send(0, LAT);
        send(30, LAT);
        send(60, FAR);
        send(90, LAT);
        send(120, FAR);
        assertThat(only().exitMs()).as("two fixes outside, but not in a row").isNull();
    }

    @Test
    void aVehicleParkedAtTheFenceHasNotLeft() {
        send(0, LAT);
        send(30, LAT);
        for (int i = 0; i < 20; i++) {
            send(60 + 30 * i, AT_THE_FENCE);
        }
        assertThat(only().exitMs()).isNull();
        assertThat(state.stays.get(1L).out).isNull();
    }

    @Test
    void silenceAndRecordsWithoutAFixDoNotEndAStay() {
        send(0, LAT);
        send(30, LAT);
        send(noFix(60));
        send(noFix(90));
        // Three days later, still there.
        send(3 * 86_400, LAT);
        assertThat(only()).isEqualTo(new VisitRow(7, 70L, 1, at(0), null));
    }

    @Test
    void aSiteCountsOnlyWhileItIsInForce() {
        zones = List.of(Zone.circle(1, LAT, LON, 200, at(100), null));
        send(0, LAT);
        send(30, LAT);
        assertThat(visits).as("before the site began").isEmpty();
        send(120, LAT);
        send(150, LAT);
        assertThat(only().enterMs()).isEqualTo(at(120));
    }

    @Test
    void removingASiteEndsTheStayWhenTheSiteStopped() {
        send(0, LAT);
        send(30, LAT);
        zones = List.of(Zone.circle(1, LAT, LON, 200, 0, at(300)));
        send(600, LAT);
        assertThat(only()).isEqualTo(new VisitRow(7, 70L, 1, at(0), at(300)));
        send(630, LAT);
        assertThat(visits).as("no new stay at a removed site").hasSize(1);
    }

    @Test
    void aChangeOfOwnerEndsTheStayAtTheLastRecordOfTheOldOwner() {
        send(0, LAT);
        send(30, LAT);
        send(fix(600, 8, LAT));
        assertThat(only()).isEqualTo(new VisitRow(7, 70L, 1, at(0), at(30)));
        assertThat(state.stays).isNull();
    }

    @Test
    void overlappingSitesEachGetTheirStay() {
        zones = List.of(Zone.circle(1, LAT, LON, 200, 0, null), Zone.circle(2, LAT, LON, 1_000, 0, null));
        send(0, LAT + 500 * M);
        send(30, LAT + 500 * M);
        send(60, LAT);
        send(90, LAT);
        assertThat(visits.values()).containsExactly(new VisitRow(7, 70L, 2, at(0), null), new VisitRow(7, 70L, 1, at(60), null));
    }

    /**
     * A rewind writes the checkpoint's rows again and folds on. Wherever the checkpoint falls (before a stay, on
     * its first fix, during it, on its first fix outside) the visits must come out the same as without a rewind.
     */
    @Test
    void aReplayFromAnyCheckpointGivesTheSameVisits() throws Exception {
        ObjectMapper json = new ObjectMapper();
        List<Pos> day = new ArrayList<>();
        double[] lats = {FAR, FAR, LAT, LAT, LAT, AT_THE_FENCE, FAR, LAT, FAR, FAR, FAR, LAT, FAR, LAT, LAT, FAR, FAR};
        for (int i = 0; i < lats.length; i++) {
            day.add(fix(30L * i, 7, lats[i]));
        }
        day.forEach(this::send);
        Map<VisitKey, VisitRow> straight = new TreeMap<>(visits);
        assertThat(straight).hasSize(2);

        for (int checkpoint = 0; checkpoint <= day.size(); checkpoint++) {
            state = new EngineState();
            visits.clear();
            day.subList(0, checkpoint).forEach(this::send);
            String stored = json.writeValueAsString(state);
            // Later positions wrote their rows before the rewind...
            EngineState ahead = state;
            day.subList(checkpoint, day.size()).forEach(this::send);
            assertThat(ahead).isSameAs(state);
            // ...then the rewind: every row from the checkpoint on that the replay does not write again is removed.
            long boundary = checkpoint == day.size() ? Long.MAX_VALUE : day.get(checkpoint).ms();
            Map<VisitKey, VisitRow> rewritten = new TreeMap<>();
            state = json.readValue(stored, EngineState.class);
            Outputs out = new Outputs();
            Engine.reemit(state, (tenant, vehicle) -> Settings.DEFAULTS.withZones(zones), out);
            for (Pos p : day.subList(checkpoint, day.size())) {
                Engine.fold(state, p, (tenant, vehicle) -> Settings.DEFAULTS.withZones(zones), out);
            }
            out.visits().forEach((key, row) -> {
                if (row == null) {
                    visits.remove(key);
                } else {
                    visits.put(key, row);
                    rewritten.put(key, row);
                }
            });
            visits.keySet().removeIf(key -> key.enterMs() >= boundary && !rewritten.containsKey(key));
            assertThat(visits).as("checkpoint before position %d", checkpoint).isEqualTo(straight);
        }
    }
}
