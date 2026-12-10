package com.intrafleettech.codec;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Test vectors are Teltonika's published examples as reproduced in the research notes
 * (teltonika_devices_and_protocol.md, section 3). Each was checked there by recomputing its CRC.
 * Verification item V-9 in progress.md: confirm them against the wiki in a browser.
 */
class AvlCodecTest {

    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    static final String CODEC8_ONE_RECORD =
            "000000000000003608010000016B40D8EA30010000000000000000000000000000000105021503010101425E0F01F10000601A014E0000000000000000010000C7CF";
    static final String CODEC8_MINIMAL =
            "000000000000002808010000016B40D9AD80010000000000000000000000000000000103021503010101425E100000010000F22A";
    static final String CODEC8_TWO_RECORDS =
            "000000000000004308020000016B40D57B480100000000000000000000000000000001010101000000000000016B40D5C198010000000000000000000000000000000101010101000000020000252C";
    static final String CODEC8E_ONE_RECORD =
            "000000000000004A8E010000016B412CEE000100000000000000000000000000000000010005000100010100010011001D00010010015E2C880002000B000000003544C87A000E000000001DD7E06A00000100002994";

    @Test
    void decodesTheCodec8ExampleWithEveryReadingSize() {
        AvlPacket packet = AvlCodec.decodeFrame(HEX.parseHex(CODEC8_ONE_RECORD));

        assertThat(packet.codecId()).isEqualTo(CodecIds.CODEC_8);
        assertThat(packet.records()).hasSize(1);
        AvlRecord record = packet.records().getFirst();
        assertThat(record.timestampMillis()).isEqualTo(0x0000016B40D8EA30L);
        assertThat(record.priority()).isEqualTo(1);
        assertThat(record.hasFix()).isFalse();
        assertThat(record.eventIoId()).isEqualTo(1);
        assertThat(record.io()).extracting(IoElement::id).containsExactly(21, 1, 66, 241, 78);
        assertThat(record.ioElement(21).orElseThrow().unsignedValue()).isEqualTo(3);
        assertThat(record.ioElement(1).orElseThrow().unsignedValue()).isEqualTo(1);
        assertThat(record.ioElement(66).orElseThrow().unsignedValue()).isEqualTo(24079);
        assertThat(record.ioElement(241).orElseThrow().unsignedValue()).isEqualTo(24602);
        assertThat(record.ioElement(78).orElseThrow().length()).isEqualTo(8);
        assertThat(record.ioElement(78).orElseThrow().unsignedValue()).isZero();
    }

    @Test
    void decodesTheOtherCodec8Examples() {
        assertThat(AvlCodec.decodeFrame(HEX.parseHex(CODEC8_MINIMAL)).records()).hasSize(1);
        AvlPacket two = AvlCodec.decodeFrame(HEX.parseHex(CODEC8_TWO_RECORDS));
        assertThat(two.records()).hasSize(2);
        assertThat(two.records().get(1).timestampMillis()).isGreaterThan(two.records().get(0).timestampMillis());
    }

    @Test
    void decodesTheCodec8ExtendedExample() {
        AvlPacket packet = AvlCodec.decodeFrame(HEX.parseHex(CODEC8E_ONE_RECORD));

        assertThat(packet.codecId()).isEqualTo(CodecIds.CODEC_8_EXTENDED);
        AvlRecord record = packet.records().getFirst();
        assertThat(record.eventIoId()).isEqualTo(1);
        assertThat(record.io()).extracting(IoElement::id).containsExactly(1, 17, 16, 11, 14);
        assertThat(record.ioElement(17).orElseThrow().unsignedValue()).isEqualTo(0x001D);
        assertThat(record.ioElement(16).orElseThrow().unsignedValue()).isEqualTo(0x015E2C88L);
        assertThat(record.ioElement(11).orElseThrow().unsignedValue()).isEqualTo(0x3544C87AL);
    }

    @Test
    void reEncodingTheExamplesGivesIdenticalBytes() {
        for (String vector : List.of(CODEC8_ONE_RECORD, CODEC8_MINIMAL, CODEC8_TWO_RECORDS, CODEC8E_ONE_RECORD)) {
            byte[] frame = HEX.parseHex(vector);
            assertThat(HEX.formatHex(AvlCodec.encodeFrame(AvlCodec.decodeFrame(frame)))).isEqualTo(vector);
        }
    }

    @Test
    void acknowledgementIsFourBytesBigEndian() {
        assertThat(HEX.formatHex(AvlCodec.acknowledgement(1))).isEqualTo("00000001");
        assertThat(HEX.formatHex(AvlCodec.acknowledgement(2))).isEqualTo("00000002");
    }

    @Test
    void rejectsABadCrc() {
        byte[] frame = HEX.parseHex(CODEC8_ONE_RECORD);
        frame[frame.length - 1] ^= 0x01;
        assertThatThrownBy(() -> AvlCodec.decodeFrame(frame)).isInstanceOf(CodecException.class).hasMessageContaining("CRC");
    }

    @Test
    void rejectsMismatchedRecordCounts() {
        byte[] data = Frames.unwrap(HEX.parseHex(CODEC8_ONE_RECORD));
        data[data.length - 1] = 2;
        assertThatThrownBy(() -> AvlCodec.decodeFrame(Frames.wrap(data))).isInstanceOf(CodecException.class);
    }

    @Test
    void codec8RefusesReadingsAbove255() {
        AvlRecord record = new AvlRecord(0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(IoElement.ofUnsigned(385, 1, 1)));
        assertThatThrownBy(() -> AvlCodec.encodeFrame(new AvlPacket(CodecIds.CODEC_8, List.of(record))))
                .isInstanceOf(CodecException.class);
    }

    @Test
    void longitudeIsReadBeforeLatitudeAndBothAreSigned() {
        // Harare is east and south: positive longitude, negative latitude.
        AvlRecord record = new AvlRecord(1_700_000_000_000L, 0, 310_522_000, -178_292_000, 1490, 90, 9, 60, 0, List.of());
        AvlRecord decoded = roundTrip(CodecIds.CODEC_8_EXTENDED, List.of(record)).getFirst();
        assertThat(decoded.longitudeDegrees()).isEqualTo(31.0522);
        assertThat(decoded.latitudeDegrees()).isEqualTo(-17.8292);
    }

    @Test
    void roundTripsTenThousandRandomRecords() {
        Random random = new Random(20261209);
        for (int i = 0; i < 10_000; i++) {
            boolean extended = random.nextBoolean();
            AvlRecord record = randomRecord(random, extended);
            int codec = extended ? CodecIds.CODEC_8_EXTENDED : CodecIds.CODEC_8;
            assertThat(roundTrip(codec, List.of(record))).containsExactly(record);
        }
    }

    private static List<AvlRecord> roundTrip(int codecId, List<AvlRecord> records) {
        return AvlCodec.decodeFrame(AvlCodec.encodeFrame(new AvlPacket(codecId, records))).records();
    }

    /** Builds a record whose readings are already in wire order (1-, 2-, 4-, 8-byte groups, then variable). */
    static AvlRecord randomRecord(Random random, boolean extended) {
        int maxId = extended ? 0xFFFF : 0xFF;
        List<IoElement> io = new ArrayList<>();
        for (int size : new int[]{1, 2, 4, 8}) {
            int count = random.nextInt(5);
            for (int j = 0; j < count; j++) {
                byte[] value = new byte[size];
                random.nextBytes(value);
                io.add(new IoElement(random.nextInt(maxId + 1), value, false));
            }
        }
        if (extended) {
            int count = random.nextInt(3);
            for (int j = 0; j < count; j++) {
                byte[] value = new byte[random.nextInt(40)];
                random.nextBytes(value);
                io.add(IoElement.ofVariable(random.nextInt(0x10000), value));
            }
        }
        return new AvlRecord(
                random.nextLong(0, 4_000_000_000_000L),
                random.nextInt(3),
                random.nextInt(-1_800_000_000, 1_800_000_001),
                random.nextInt(-900_000_000, 900_000_001),
                random.nextInt(-32768, 32768),
                random.nextInt(360),
                random.nextInt(256),
                random.nextInt(65536),
                random.nextInt(maxId + 1),
                io);
    }
}
