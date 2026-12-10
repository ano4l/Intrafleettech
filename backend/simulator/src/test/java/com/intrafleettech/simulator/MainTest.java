package com.intrafleettech.simulator;

import com.intrafleettech.codec.Imei;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MainTest {

    @Test
    void generatesValidImeisFromPrefix() {
        List<String> imeis = Main.generateImeis("35630704", 3);
        assertThat(imeis).hasSize(3).allSatisfy(imei -> assertThat(Imei.isValid(imei)).isTrue());
        assertThat(imeis.get(0)).startsWith("35630704000001");
        assertThat(imeis.get(2)).startsWith("35630704000003");
    }

    @Test
    void parsesOptions() {
        Main.Options o = Main.parse(new String[] {
                "--host", "traccar", "--port=5027", "--imei", "356307042441013", "--count", "2",
                "--imei-prefix", "35630704", "--model", "fmc920", "--route", "harare-mutare", "--scenario", "no-fix",
                "--interval", "10", "--speedup", "60", "--start", "2026-01-01T00:00:00Z",
                "--offline-after", "5", "--offline-minutes", "15"});
        assertThat(o.host()).isEqualTo("traccar");
        assertThat(o.imeis()).hasSize(3).first().isEqualTo("356307042441013");
        assertThat(o.model()).isEqualTo(TrackerModel.FMC920);
        assertThat(o.scenario()).isEqualTo(Scenario.NO_FIX);
        assertThat(o.interval()).isEqualTo(10);
        assertThat(o.speedup()).isEqualTo(60.0);
        assertThat(o.start()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(o.offlineAfter()).isEqualTo(5);
        assertThat(o.offlineMinutes()).isEqualTo(15);

        assertThatThrownBy(() -> Main.parse(new String[] {"--imei", "123"})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Main.parse(new String[] {})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Main.parse(new String[] {"--imei", "356307042441013", "--bogus", "1"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Main.parse(new String[] {"--imei", "356307042441013", "--offline-after", "1"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void runsSeveralTrackersAgainstAServer() throws Exception {
        try (FakeServer server = new FakeServer()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int code = Main.run(new String[] {
                    "--host", "127.0.0.1", "--port", String.valueOf(server.port()), "--count", "3",
                    "--imei-prefix", "35630704", "--route", "harare-mutare", "--scenario", "duplicates",
                    "--interval", "120"}, new PrintStream(out, true, StandardCharsets.UTF_8), System.err);

            String output = out.toString(StandardCharsets.UTF_8);
            assertThat(code).as(output).isZero();
            assertThat(output.lines()).hasSize(3).allSatisfy(line -> assertThat(line).contains(" OK "));
            assertThat(server.imeis).containsExactlyInAnyOrderElementsOf(Main.generateImeis("35630704", 3));
            assertThat(server.errors).isEmpty();
        }
    }

    @Test
    void goldenAndRejection() throws Exception {
        try (FakeServer server = new FakeServer()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PrintStream print = new PrintStream(out, true, StandardCharsets.UTF_8);
            String[] args = {"--host", "127.0.0.1", "--port", String.valueOf(server.port()), "--imei",
                    "356307042441013", "--golden"};

            assertThat(Main.run(args, print, System.err)).isZero();
            assertThat(server.records()).hasSize(1);
            assertThat(server.records().get(0).io()).isEqualTo(GoldenRecord.allPilotReadings(Instant.EPOCH).io());

            server.accept = false;
            assertThat(Main.run(args, print, System.err)).isEqualTo(1);
            assertThat(out.toString(StandardCharsets.UTF_8)).contains("REJECTED");
        }
    }
}
