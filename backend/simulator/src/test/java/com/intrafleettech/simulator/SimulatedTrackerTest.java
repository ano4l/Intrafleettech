package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulatedTrackerTest {

    private static final String IMEI = "356307042441013";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final List<AvlRecord> RECORDS = ScenarioGenerator.drive(TrackerModel.FMC150,
            Route.classpath("harare-mutare"), Instant.parse("2026-01-10T08:00:00Z"), 30, 12);

    private FakeServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new FakeServer();
    }

    @AfterEach
    void stopServer() throws IOException {
        server.close();
        assertThat(server.errors).isEmpty();
    }

    private SimulatedTracker connect() throws IOException {
        return SimulatedTracker.connect("127.0.0.1", server.port(), IMEI, TIMEOUT);
    }

    @Test
    void handshakeIsAcceptedAndAcksAreCorrect() throws Exception {
        try (SimulatedTracker tracker = connect()) {
            assertThat(tracker.accepted()).isTrue();
            assertThat(tracker.isConnected()).isTrue();
            assertThat(tracker.send(RECORDS.subList(0, 3))).isEqualTo(3);
            assertThat(tracker.send(RECORDS.subList(3, 4))).isEqualTo(1);
            tracker.sendAll(RECORDS.subList(4, 12), 3);
        }
        FakeServer.await(() -> server.packets.size() == 5);
        assertThat(server.imeis).containsExactly(IMEI);
        assertThat(server.packetSizes()).containsExactly(3, 1, 3, 3, 2);
        assertThat(server.records()).isEqualTo(RECORDS);
    }

    @Test
    void rejectedImei() throws Exception {
        server.accept = false;
        try (SimulatedTracker tracker = connect()) {
            assertThat(tracker.accepted()).isFalse();
            assertThat(tracker.isConnected()).isFalse();
            assertThatThrownBy(() -> tracker.send(RECORDS.subList(0, 1))).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> tracker.sendTwice(RECORDS.subList(0, 1))).isInstanceOf(IllegalStateException.class);
        }
        assertThat(server.packets).isEmpty();
    }

    @Test
    void wrongAckMakesTheTrackerResendTheSameRecords() throws Exception {
        server.wrongAcks.set(1);
        try (SimulatedTracker tracker = connect()) {
            assertThat(tracker.send(RECORDS.subList(0, 4))).isEqualTo(4);
        }
        assertThat(server.packets).hasSize(2);
        assertThat(server.packets.get(0).records()).isEqualTo(RECORDS.subList(0, 4));
        assertThat(server.packets.get(1).records()).isEqualTo(RECORDS.subList(0, 4));
        assertThat(server.frames.get(1)).isEqualTo(server.frames.get(0));
    }

    @Test
    void persistentWrongAcksFailAfterThreeResends() throws Exception {
        server.wrongAcks.set(100);
        try (SimulatedTracker tracker = connect()) {
            assertThatThrownBy(() -> tracker.send(RECORDS.subList(0, 2)))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("acknowledged 3 instead of 2");
        }
        assertThat(server.packets).hasSize(1 + SimulatedTracker.MAX_RESENDS);
    }

    @Test
    void commandBeforeAckIsAnsweredAndTheAckStillCompletes() throws Exception {
        server.commandsBeforeAck.add("getinfo");
        try (SimulatedTracker tracker = connect()) {
            assertThat(tracker.send(RECORDS.subList(0, 2))).isEqualTo(2);
            assertThat(tracker.receivedCommands()).containsExactly("getinfo");
            assertThat(tracker.send(RECORDS.subList(2, 3))).isEqualTo(1);
            FakeServer.await(() -> server.commandResponses.size() == 1);
        }
        assertThat(server.commandResponses).containsExactly("SIM getinfo");
        assertThat(server.packetSizes()).containsExactly(2, 1);
    }

    @Test
    void idleCommandsAreAnsweredByPollCommands() throws Exception {
        try (SimulatedTracker tracker = connect()) {
            tracker.send(RECORDS.subList(0, 1));
            server.sendCommandNow("setdigout 1");
            server.sendCommandNow("getver");
            int handled = 0;
            while (handled < 2) {
                int n = tracker.pollCommands(Duration.ofMillis(500));
                assertThat(n).isPositive();
                handled += n;
            }
            assertThat(tracker.pollCommands(Duration.ofMillis(20))).isZero();
            assertThat(tracker.receivedCommands()).containsExactly("setdigout 1", "getver");
            FakeServer.await(() -> server.commandResponses.size() == 2);
            assertThat(tracker.send(RECORDS.subList(1, 2))).isEqualTo(1);
        }
        assertThat(server.commandResponses).containsExactly("SIM setdigout 1", "SIM getver");
    }

    @Test
    void sendTwiceProducesTwoIdenticalFrames() throws Exception {
        try (SimulatedTracker tracker = connect()) {
            tracker.sendTwice(RECORDS.subList(0, 5));
        }
        assertThat(server.frames).hasSize(2);
        assertThat(server.frames.get(1)).isEqualTo(server.frames.get(0));
        assertThat(server.packets.get(0).records()).isEqualTo(RECORDS.subList(0, 5));
    }

    @Test
    void packetSizeLimits() throws Exception {
        try (SimulatedTracker tracker = connect()) {
            List<AvlRecord> many = new ArrayList<>();
            while (many.size() < 256) {
                many.addAll(RECORDS);
            }
            assertThatThrownBy(() -> tracker.send(many.subList(0, 256))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> tracker.send(List.of())).isInstanceOf(IllegalArgumentException.class);
            assertThat(tracker.send(many.subList(0, 255))).isEqualTo(255);
        }
    }

    @Test
    void serverDroppingTheConnectionIsAnIoError() throws Exception {
        server.dropOnPacket = true;
        try (SimulatedTracker tracker = connect()) {
            assertThatThrownBy(() -> tracker.send(RECORDS.subList(0, 1))).isInstanceOf(IOException.class);
            assertThat(tracker.isConnected()).isFalse();
            assertThatThrownBy(() -> tracker.send(RECORDS.subList(0, 1))).isInstanceOf(IOException.class);
        }
    }

    @Test
    void connectRejectsMalformedImei() {
        assertThatThrownBy(() -> SimulatedTracker.connect("127.0.0.1", server.port(), "12345", TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
