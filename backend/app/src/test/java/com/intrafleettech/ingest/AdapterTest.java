package com.intrafleettech.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.codec.AvlCodec;
import com.intrafleettech.codec.AvlPacket;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.CodecIds;
import com.intrafleettech.simulator.GoldenRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Both adapters must turn the GoldenRecord into exactly the readings in {@link GoldenExpectations}. */
class AdapterTest {

    private static final Instant TIME = Instant.parse("2026-12-09T08:15:30Z");
    private final ObjectMapper json = new ObjectMapper();

    private static void assertGolden(TelemetryRecord record) {
        assertThat(record.deviceTime()).isEqualTo(TIME);
        assertThat(record.lat()).isCloseTo(GoldenExpectations.LAT, org.assertj.core.data.Offset.offset(1e-7));
        assertThat(record.lon()).isCloseTo(GoldenExpectations.LON, org.assertj.core.data.Offset.offset(1e-7));
        assertThat(record.altitudeM()).isEqualTo(GoldenExpectations.ALTITUDE);
        assertThat(record.courseDeg()).isEqualTo(GoldenExpectations.COURSE);
        assertThat(record.satellites()).isEqualTo(GoldenExpectations.SATELLITES);
        assertThat(record.speedKmh()).isEqualTo(GoldenExpectations.SPEED_KMH);
        assertThat(record.fixValid()).isTrue();
        assertThat(record.eventIoId()).isZero();
        assertThat(record.priority()).isZero();
        for (Map.Entry<String, Object> expected : GoldenExpectations.READINGS.entrySet()) {
            assertThat(record.readings()).as(expected.getKey()).containsKey(expected.getKey());
            Object actual = record.readings().get(expected.getKey());
            assertThat(GoldenExpectations.same(expected.getValue(), actual))
                    .as("%s: expected %s but was %s", expected.getKey(), expected.getValue(), actual).isTrue();
        }
    }

    @Test
    void codecRecordsAfterAWireRoundTrip() {
        AvlRecord golden = GoldenRecord.allPilotReadings(TIME);
        AvlPacket decoded = AvlCodec.decodeFrame(AvlCodec.encodeFrame(new AvlPacket(CodecIds.CODEC_8, List.of(golden))));
        TelemetryRecord record = AvlRecordAdapter.toRecord("356307042441013", decoded.records().getFirst(), TIME,
                TelemetryRecord.Source.OWN_GATEWAY, null);
        assertGolden(record);
        assertThat(record.readings()).hasSize(GoldenExpectations.READINGS.size());
    }

    /**
     * Traccar 6.18.1's JSON for the GoldenRecord on a device with no model, built from its TeltonikaProtocolDecoder:
     * named and converted where it does so for every model, raw "io&lt;id&gt;" otherwise, speed in knots, 253 as an
     * alarm, the iButton read little-endian. The real-Traccar golden test checks this against the running gateway.
     */
    @Test
    void traccarJson() throws Exception {
        String position = """
                {"id": 991, "deviceId": 7, "protocol": "teltonika",
                 "serverTime": "2026-12-09T08:15:31.000+00:00", "deviceTime": "2026-12-09T08:15:30.000+00:00",
                 "fixTime": "2026-12-09T08:15:30.000+00:00", "valid": true,
                 "latitude": -17.8292, "longitude": 31.0522, "altitude": 1490.0, "speed": %s, "course": 123.0,
                 "attributes": {"priority": 0, "sat": 11, "event": 0, "ignition": true, "motion": true, "rssi": 4,
                   "io69": 1, "io80": 1, "in1": true, "io81": 77, "io82": 33, "io89": 62, "alarm": "hardBraking",
                   "io254": 25, "io255": 112, "io250": 1, "io252": 0, "power": 27.65, "battery": 4.012, "io24": 77,
                   "io85": 1450, "io84": 3105, "io115": 865, "io110": 254, "pdop": 1.2, "hdop": 0.8,
                   "odometer": 412884123, "tripOdometer": 154321, "operator": 64804, "io83": 1234567,
                   "io87": 412900456, "io102": 345678, "io105": 412900999, "io107": 1234999, "io103": 345999,
                   "io12": 7777, "driverUniqueId": "D4C3B2A104030201",
                   "distance": 12.5, "totalDistance": 50000.0, "raw": "000000000000"}}
                """.formatted(77 / 1.852);
        JsonNode node = json.readTree(position);
        TelemetryRecord record = TraccarPositionAdapter.toRecord("356307042441013", node, TelemetryRecord.Source.TRACCAR);
        assertGolden(record);
        assertThat(record.readings()).hasSize(GoldenExpectations.READINGS.size());
        assertThat(record.sourceRef()).isEqualTo("traccar:991");
    }

    /**
     * The JSON a real Traccar 6.18.1 forwarded for the GoldenRecord (captured by TraccarGatewayTest, saved as a
     * resource). Re-capture on every Traccar upgrade: target/golden/ after running TraccarGatewayTest.
     */
    @Test
    void capturedTraccarForward() throws Exception {
        JsonNode payload;
        try (var in = getClass().getResourceAsStream("/traccar/forward-golden-6.18.1.json")) {
            payload = json.readTree(in);
        }
        assertThat(payload.path("device").path("model").isNull()).as("devices are registered without a model").isTrue();
        TelemetryRecord record = TraccarPositionAdapter.toRecord(payload.path("device").path("uniqueId").asText(),
                payload.path("position"), TelemetryRecord.Source.TRACCAR);
        for (Map.Entry<String, Object> expected : GoldenExpectations.READINGS.entrySet()) {
            assertThat(GoldenExpectations.same(expected.getValue(), record.readings().get(expected.getKey())))
                    .as("%s: expected %s but was %s", expected.getKey(), expected.getValue(), record.readings().get(expected.getKey()))
                    .isTrue();
        }
        assertThat(record.readings()).hasSize(GoldenExpectations.READINGS.size());
        assertThat(record.speedKmh()).isEqualTo(GoldenExpectations.SPEED_KMH);
        assertThat(record.fixValid()).isTrue();
    }

    @Test
    void noFixMeansNoCoordinates() throws Exception {
        JsonNode node = json.readTree("""
                {"deviceTime": "2026-12-09T08:15:30Z", "serverTime": "2026-12-09T08:15:30Z", "valid": false,
                 "latitude": -17.8, "longitude": 31.0, "speed": 0, "attributes": {"sat": 0}}""");
        TelemetryRecord record = TraccarPositionAdapter.toRecord("356307042441013", node, TelemetryRecord.Source.TRACCAR);
        assertThat(record.fixValid()).isFalse();
        assertThat(record.lat()).isNull();
        assertThat(record.lon()).isNull();
    }

    @Test
    void unknownReadingsAreKept() throws Exception {
        JsonNode node = json.readTree("""
                {"deviceTime": 1765268130000, "serverTime": 1765268131000, "valid": true,
                 "latitude": -17.8, "longitude": 31.0, "speed": 10,
                 "attributes": {"sat": 9, "io9999": 5, "io385": "0a0b", "somethingNew": "x"}}""");
        TelemetryRecord record = TraccarPositionAdapter.toRecord("356307042441013", node, TelemetryRecord.Source.TRACCAR);
        assertThat(record.readings()).containsEntry("io_9999", 5L).containsEntry("io_385", "0a0b")
                .containsEntry("gw_somethingNew", "x");
        assertThat(record.deviceTime()).isEqualTo(Instant.ofEpochMilli(1765268130000L));
    }
}
