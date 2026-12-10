package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ScenarioRunnerTest {

    private static final String IMEI = "356307042441013";
    private static final Instant START = Instant.parse("2026-01-10T08:00:00Z");

    private FakeServer server;
    private SimulatedTracker tracker;

    @BeforeEach
    void start() throws IOException {
        server = new FakeServer();
        tracker = SimulatedTracker.connect("127.0.0.1", server.port(), IMEI, Duration.ofSeconds(5));
    }

    @AfterEach
    void stop() throws IOException {
        tracker.close();
        server.close();
        assertThat(server.errors).isEmpty();
    }

    private static List<AvlRecord> drive(int count) {
        return ScenarioGenerator.drive(TrackerModel.FMC150, Route.classpath("harare-bulawayo"), START, 30, count);
    }

    @Test
    void unpacedDefaultsTo50PerPacket() throws Exception {
        List<AvlRecord> records = drive(120);
        ScenarioRunner.RunReport report = ScenarioRunner.run(tracker, records, ScenarioRunner.RunOptions.defaults());

        assertThat(report).isEqualTo(new ScenarioRunner.RunReport(120, 3, 0));
        assertThat(server.packetSizes()).containsExactly(50, 50, 20);
        assertThat(server.records()).isEqualTo(records);
    }

    @Test
    void offlineBacklogArrivesOnceOldestFirstAfterTheOutage() throws Exception {
        List<AvlRecord> records = drive(200);
        // Outage from record 5 for 60 minutes of record time = 120 records at 30 s.
        ScenarioRunner.RunOptions options = ScenarioRunner.RunOptions.defaults().withPerPacket(1).withOffline(5, 60);
        ScenarioRunner.RunReport report = ScenarioRunner.run(tracker, records, options);

        List<Integer> expectedSizes = new ArrayList<>(Collections.nCopies(5, 1));
        expectedSizes.addAll(List.of(50, 50, 20));
        expectedSizes.addAll(Collections.nCopies(75, 1));
        assertThat(server.packetSizes()).isEqualTo(expectedSizes);
        // Every record exactly once, oldest first.
        assertThat(server.records()).isEqualTo(records);
        assertThat(server.packets.get(5).records().get(0)).isEqualTo(records.get(5));
        assertThat(server.packets.get(7).records().get(19)).isEqualTo(records.get(124));
        assertThat(report).isEqualTo(new ScenarioRunner.RunReport(200, 83, 0));
    }

    @Test
    void outageRunningPastTheEndIsFlushedAtTheEnd() throws Exception {
        List<AvlRecord> records = drive(30);
        ScenarioRunner.RunOptions options = ScenarioRunner.RunOptions.defaults().withPerPacket(4).withOffline(10, 600);
        ScenarioRunner.run(tracker, records, options);

        // Records 8 and 9 were waiting in a part-filled packet when the outage began, so they join the backlog.
        assertThat(server.packetSizes()).containsExactly(4, 4, 22);
        assertThat(server.records()).isEqualTo(records);
    }

    @Test
    void everyFifthPacketIsSentTwice() throws Exception {
        List<AvlRecord> records = drive(100);
        ScenarioRunner.RunOptions options = ScenarioRunner.RunOptions.defaults()
                .withPerPacket(10).withDuplicateEvery(Scenario.DUPLICATE_EVERY);
        ScenarioRunner.RunReport report = ScenarioRunner.run(tracker, records, options);

        assertThat(report).isEqualTo(new ScenarioRunner.RunReport(100, 10, 2));
        assertThat(server.frames).hasSize(12);
        assertThat(server.frames.get(5)).isEqualTo(server.frames.get(4));
        assertThat(server.frames.get(11)).isEqualTo(server.frames.get(10));
        assertThat(server.records().stream().distinct().toList()).isEqualTo(records);
    }

    @Test
    void pacedRunSendsOneRecordPerPacketByDefault() throws Exception {
        List<AvlRecord> records = drive(6);
        long started = System.nanoTime();
        // 150 s of record time at 5,000x = 30 ms.
        ScenarioRunner.RunReport report = ScenarioRunner.run(tracker, records,
                ScenarioRunner.RunOptions.defaults().withSpeedup(5_000));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(report).isEqualTo(new ScenarioRunner.RunReport(6, 6, 0));
        assertThat(elapsedMs).isGreaterThanOrEqualTo(25).isLessThan(2_000);
        assertThat(server.records()).isEqualTo(records);
    }

    @Test
    void futureRecordDoesNotStallPacing() throws Exception {
        List<AvlRecord> records = ScenarioGenerator.generate(Scenario.FUTURE_TIMESTAMP, TrackerModel.FMC920,
                Route.classpath("harare-mutare"), START, 600, 1);
        long started = System.nanoTime();
        ScenarioRunner.run(tracker, records, ScenarioRunner.RunOptions.defaults().withSpeedup(1_000_000).withPerPacket(50));
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2_000);
        assertThat(server.records()).isEqualTo(records);
    }
}
