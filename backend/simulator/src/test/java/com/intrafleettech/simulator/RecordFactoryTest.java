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

class RecordFactoryTest {

    private static final Instant T = Instant.parse("2026-03-01T06:00:00Z");

    private static VehicleState driving() {
        return new VehicleState().time(T).lat(-17.8292).lon(31.0522).altitudeM(1490).headingDeg(170)
                .speedKmh(82).satellites(11).ignition(true).moving(true).odometerM(150_000_123)
                .tripOdometerM(12_345).fuelPct(71).fuelUsedL(49_500.25).engineMinutes(250_000);
    }

    private static List<Integer> ids(AvlRecord record) {
        return record.io().stream().map(IoElement::id).toList();
    }

    private static AvlRecord roundTrip(AvlRecord record) {
        byte[] frame = AvlCodec.encodeFrame(new AvlPacket(CodecIds.CODEC_8_EXTENDED, List.of(record)));
        return AvlCodec.decodeFrame(frame).records().get(0);
    }

    @Test
    void fmc920CarriesOnlyCommonReadings() {
        RecordFactory factory = new RecordFactory(TrackerModel.FMC920);
        AvlRecord record = factory.record(driving().driverTag(0x1122334455667788L), 0, 0);

        assertThat(ids(record)).doesNotContainAnyElementsOf(RecordFactory.CAN_IDS);
        assertThat(ids(record)).containsExactly(239, 240, 21, 69, 80, 66, 67, 24, 16, 199, 241);
        assertThat(record.latitude()).isEqualTo(-178_292_000);
        assertThat(record.longitude()).isEqualTo(310_522_000);
        assertThat(record.speed()).isEqualTo(82);
        assertThat(record.timestamp()).isEqualTo(T);
        assertThat(roundTrip(record)).isEqualTo(record);
    }

    @Test
    void fmc150CarriesCanReadingsAndDriverTagOnlyWhenPresented() {
        RecordFactory factory = new RecordFactory(TrackerModel.FMC150);

        AvlRecord noTag = factory.record(driving(), 0, 0);
        assertThat(ids(noTag)).contains(81, 85, 89, 83, 87, 102, 115).doesNotContain(78);
        assertThat(noTag.ioElement(83).orElseThrow().unsignedValue()).isEqualTo(495_003);
        assertThat(noTag.ioElement(87).orElseThrow().unsignedValue()).isEqualTo(150_000_123);
        assertThat(noTag.ioElement(115).orElseThrow().unsignedValue()).isBetween(840L, 880L);
        assertThat(noTag.ioElement(66).orElseThrow().unsignedValue()).isBetween(27_000L, 28_500L);
        assertThat(noTag.ioElement(241).orElseThrow().unsignedValue()).isEqualTo(64_804);
        assertThat(roundTrip(noTag)).isEqualTo(noTag);

        AvlRecord tagged = factory.record(driving().driverTag(0x1122334455667788L), 78, 1);
        IoElement tag = tagged.ioElement(78).orElseThrow();
        assertThat(tag.length()).isEqualTo(8);
        assertThat(tag.unsignedValue()).isEqualTo(0x1122334455667788L);
        assertThat(tagged.eventIoId()).isEqualTo(78);
        assertThat(tagged.priority()).isEqualTo(1);
        assertThat(roundTrip(tagged)).isEqualTo(tagged);
    }

    @Test
    void readingSizesFollowTheBrief() {
        AvlRecord record = new RecordFactory(TrackerModel.FMC150)
                .record(driving().driverTag(5).overspeedKmh(121), 0, 1);
        int[][] expected = {
                {239, 1}, {240, 1}, {21, 1}, {69, 1}, {80, 1}, {81, 1}, {89, 1}, {255, 1},
                {66, 2}, {67, 2}, {24, 2}, {85, 2}, {115, 2},
                {16, 4}, {199, 4}, {241, 4}, {83, 4}, {87, 4}, {102, 4},
                {78, 8}};
        assertThat(record.io()).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            assertThat(record.io().get(i).id()).isEqualTo(expected[i][0]);
            assertThat(record.io().get(i).length()).isEqualTo(expected[i][1]);
        }
        assertThat(record.eventIoId()).isEqualTo(255);
        assertThat(record.ioElement(255).orElseThrow().unsignedValue()).isEqualTo(121);
        assertThat(roundTrip(record)).isEqualTo(record);
    }

    @Test
    void noFixRecordHasZeroPositionAndSpeed() {
        for (TrackerModel model : TrackerModel.values()) {
            AvlRecord record = new RecordFactory(model).record(driving().satellites(0), 0, 0);
            assertThat(record.latitude()).isZero();
            assertThat(record.longitude()).isZero();
            assertThat(record.speed()).isZero();
            assertThat(record.satellites()).isZero();
            assertThat(record.hasFix()).isFalse();
            assertThat(record.ioElement(69).orElseThrow().unsignedValue()).isEqualTo(2);
            assertThat(record.ioElement(24).orElseThrow().unsignedValue()).isZero();
            assertThat(roundTrip(record)).isEqualTo(record);
        }
    }

    @Test
    void parkedRecordReportsIgnitionOffAndHomeOnStop() {
        AvlRecord record = new RecordFactory(TrackerModel.FMC150)
                .record(driving().ignition(false).moving(false).speedKmh(0), 239, 1);
        assertThat(record.ioElement(239).orElseThrow().unsignedValue()).isZero();
        assertThat(record.ioElement(240).orElseThrow().unsignedValue()).isZero();
        assertThat(record.ioElement(80).orElseThrow().unsignedValue()).isZero();
        assertThat(record.ioElement(85).orElseThrow().unsignedValue()).isZero();
        assertThat(record.ioElement(69).orElseThrow().unsignedValue()).isEqualTo(1);
    }

    @Test
    void everyScenarioRecordRoundTrips() {
        for (TrackerModel model : TrackerModel.values()) {
            for (Scenario scenario : Scenario.values()) {
                List<AvlRecord> records = ScenarioGenerator.generate(scenario, model,
                        Route.classpath("harare-mutare"), T, 60, 3);
                for (int from = 0; from < records.size(); from += 255) {
                    List<AvlRecord> chunk = records.subList(from, Math.min(records.size(), from + 255));
                    byte[] frame = AvlCodec.encodeFrame(new AvlPacket(CodecIds.CODEC_8_EXTENDED, chunk));
                    assertThat(AvlCodec.decodeFrame(frame).records()).isEqualTo(chunk);
                }
                if (model == TrackerModel.FMC920) {
                    assertThat(records).allSatisfy(r -> assertThat(ids(r)).doesNotContainAnyElementsOf(RecordFactory.CAN_IDS));
                }
            }
        }
    }
}
