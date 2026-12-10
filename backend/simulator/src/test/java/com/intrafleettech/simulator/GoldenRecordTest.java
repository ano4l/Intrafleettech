package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlCodec;
import com.intrafleettech.codec.AvlPacket;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.CodecIds;
import com.intrafleettech.codec.IoElement;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GoldenRecordTest {

    private static final Instant T = Instant.parse("2026-05-04T03:02:01.123Z");

    /** The brief's table, written out independently of GoldenRecord's own constants: {id, size, value}. */
    private static final long[][] EXPECTED = {
            {239, 1, 1}, {240, 1, 1}, {21, 1, 4}, {69, 1, 1}, {80, 1, 1}, {1, 1, 1}, {81, 1, 77}, {82, 1, 33},
            {89, 1, 62}, {253, 1, 2}, {254, 1, 25}, {255, 1, 112}, {250, 1, 1}, {252, 1, 0},
            {66, 2, 27650}, {67, 2, 4012}, {24, 2, 77}, {85, 2, 1450}, {84, 2, 3105}, {115, 2, 865}, {110, 2, 254},
            {181, 2, 12}, {182, 2, 8},
            {16, 4, 412884123}, {199, 4, 154321}, {241, 4, 64804}, {83, 4, 1234567}, {87, 4, 412900456},
            {102, 4, 345678}, {105, 4, 412900999}, {107, 4, 1234999}, {103, 4, 345999}, {12, 4, 7777},
            {78, 8, 0x01020304A1B2C3D4L}};

    @Test
    void carriesEveryValueWithExactSizeInWireOrder() {
        AvlRecord record = GoldenRecord.allPilotReadings(T);

        assertThat(record.timestamp()).isEqualTo(T);
        assertThat(record.priority()).isZero();
        assertThat(record.longitude()).isEqualTo(310_522_000);
        assertThat(record.latitude()).isEqualTo(-178_292_000);
        assertThat(record.longitudeDegrees()).isEqualTo(31.0522);
        assertThat(record.latitudeDegrees()).isEqualTo(-17.8292);
        assertThat(record.altitude()).isEqualTo(1490);
        assertThat(record.angle()).isEqualTo(123);
        assertThat(record.satellites()).isEqualTo(11);
        assertThat(record.speed()).isEqualTo(77);
        assertThat(record.eventIoId()).isZero();
        assertThat(record.io()).noneMatch(IoElement::variableLength);

        assertThat(record.io()).hasSize(EXPECTED.length);
        for (int i = 0; i < EXPECTED.length; i++) {
            IoElement element = record.io().get(i);
            assertThat(element.id()).as("position %d", i).isEqualTo((int) EXPECTED[i][0]);
            assertThat(element.length()).as("size of %d", element.id()).isEqualTo((int) EXPECTED[i][1]);
            assertThat(element.unsignedValue()).as("value of %d", element.id()).isEqualTo(EXPECTED[i][2]);
        }
    }

    @Test
    void publishedMapMatchesTheRecord() {
        assertThat(GoldenRecord.READINGS).hasSize(EXPECTED.length);
        assertThat(GoldenRecord.READINGS.keySet()).containsExactly(
                java.util.Arrays.stream(EXPECTED).map(e -> (int) e[0]).toArray(Integer[]::new));
        for (long[] e : EXPECTED) {
            assertThat(GoldenRecord.READINGS.get((int) e[0])).isEqualTo(new GoldenRecord.Reading((int) e[1], e[2]));
        }
        assertThat(RecordFactory.toFixed(GoldenRecord.LATITUDE)).isEqualTo(GoldenRecord.LATITUDE_FIXED);
        assertThat(RecordFactory.toFixed(GoldenRecord.LONGITUDE)).isEqualTo(GoldenRecord.LONGITUDE_FIXED);
    }

    @Test
    void roundTripsThroughCodec8Extended() {
        AvlRecord record = GoldenRecord.allPilotReadings(T);
        byte[] frame = AvlCodec.encodeFrame(new AvlPacket(CodecIds.CODEC_8_EXTENDED, List.of(record)));
        AvlPacket decoded = AvlCodec.decodeFrame(frame);
        assertThat(decoded.codecId()).isEqualTo(CodecIds.CODEC_8_EXTENDED);
        assertThat(decoded.records()).containsExactly(record);
    }
}
