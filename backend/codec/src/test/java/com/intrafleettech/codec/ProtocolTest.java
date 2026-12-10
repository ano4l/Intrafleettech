package com.intrafleettech.codec;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolTest {

    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    @Test
    void crcMatchesTheDocumentedExamples() {
        byte[] data = Frames.unwrap(HEX.parseHex(AvlCodecTest.CODEC8_ONE_RECORD));
        assertThat(Crc16.ibm(data)).isEqualTo(0xC7CF);
        // Standard CRC-16/ARC check value.
        assertThat(Crc16.ibm("123456789".getBytes())).isEqualTo(0xBB3D);
    }

    @Test
    void handshakeMatchesTheDocumentedExample() {
        assertThat(HEX.formatHex(Imei.encodeHandshake("356307042441013"))).isEqualTo("000F333536333037303432343431303133");
    }

    @Test
    void validatesImeiCheckDigits() {
        assertThat(Imei.isValid("356307042441013")).isTrue();
        assertThat(Imei.isValid("356307042441014")).isFalse();
        assertThat(Imei.isValid("35630704244101")).isFalse();
        assertThat(Imei.isValid("35630704244101A")).isFalse();
        assertThat(Imei.withCheckDigit("35630704244101")).isEqualTo("356307042441013");
    }

    @Test
    void codec12CommandMatchesTheDocumentedExample() {
        assertThat(HEX.formatHex(Codec12.encodeCommand("getinfo")))
                .isEqualTo("000000000000000F0C010500000007676574696E666F0100004312");
    }

    @Test
    void codec12ResponseExampleDecodes() {
        String response = "00000000000000900C010600000088494E493A323031392F372F323220373A3232205254433A323031392F372F323220373A3533205253543A32204552523A312053523A302042523A302043463A302046473A3020464C3A302054553A302F302055543A3020534D533A30204E4F4750533A303A3330204750533A31205341543A302052533A332052463A36352053463A31204D443A30010000C78F";
        Codec12.Message message = Codec12.decodeFrame(HEX.parseHex(response));
        assertThat(message.type()).isEqualTo(Codec12.TYPE_RESPONSE);
        assertThat(message.text()).startsWith("INI:2019/7/22 7:22");
    }

    @Test
    void streamDecoderHandlesSplitAndMergedReads() {
        byte[] handshake = Imei.encodeHandshake("356307042441013");
        byte[] first = HEX.parseHex(AvlCodecTest.CODEC8_ONE_RECORD);
        byte[] second = HEX.parseHex(AvlCodecTest.CODEC8E_ONE_RECORD);
        byte[] stream = concat(handshake, first, new byte[]{(byte) 0xFF}, second);

        // Feed one byte at a time: every message must still come out exactly once.
        TeltonikaStreamDecoder byteWise = new TeltonikaStreamDecoder();
        List<TeltonikaStreamDecoder.Message> messages = new ArrayList<>();
        for (byte b : stream) {
            messages.addAll(byteWise.feed(new byte[]{b}));
        }
        assertMessages(messages);
        assertThat(byteWise.pendingBytes()).isZero();

        // Feed everything at once.
        assertMessages(new TeltonikaStreamDecoder().feed(stream));
    }

    @Test
    void streamDecoderRejectsCorruptFrames() {
        TeltonikaStreamDecoder decoder = new TeltonikaStreamDecoder();
        decoder.feed(Imei.encodeHandshake("356307042441013"));
        byte[] frame = HEX.parseHex(AvlCodecTest.CODEC8_ONE_RECORD);
        frame[20] ^= 0x10;
        assertThatThrownBy(() -> decoder.feed(frame)).isInstanceOf(CodecException.class);
    }

    /** A frame built by hand around the given data, with a correct CRC. */
    private static byte[] framed(String dataHex) {
        return Frames.wrap(HEX.parseHex(dataHex));
    }

    @Test
    void messagesBeforeABrokenFrameAreNotLost() {
        TeltonikaStreamDecoder decoder = new TeltonikaStreamDecoder();
        decoder.feed(Imei.encodeHandshake("356307042441013"));
        byte[] good = HEX.parseHex(AvlCodecTest.CODEC8_ONE_RECORD);
        byte[] broken = HEX.parseHex(AvlCodecTest.CODEC8E_ONE_RECORD);
        broken[20] ^= 0x10; // CRC no longer matches
        List<TeltonikaStreamDecoder.Message> messages = decoder.feed(concat(good, broken));
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).isInstanceOf(TeltonikaStreamDecoder.AvlMessage.class);
        assertThat(decoder.failure()).isInstanceOf(CodecException.class);
        assertThatThrownBy(() -> decoder.feed(good)).isSameAs(decoder.failure());
    }

    @Test
    void intactFramesThatCannotBeDecodedAreHandedOverNotResentForEver() {
        TeltonikaStreamDecoder decoder = new TeltonikaStreamDecoder();
        decoder.feed(Imei.encodeHandshake("356307042441013"));
        byte[] good = HEX.parseHex(AvlCodecTest.CODEC8_ONE_RECORD);
        // Codec 0x10 (16), which this server does not speak, declaring two records.
        byte[] unsupported = framed("1002AABBCC02");
        // Codec 8 Extended whose record claims 65,535 readings.
        byte[] absurd = framed("8E01" + "0000016B412CEE00" + "01" + "00000000" + "00000000" + "0000" + "0000" + "00" + "0000"
                + "0000" + "FFFF" + "0000" + "0000" + "0000" + "0000" + "0000" + "01");
        List<TeltonikaStreamDecoder.Message> messages = decoder.feed(concat(unsupported, absurd, good));
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0)).isInstanceOfSatisfying(TeltonikaStreamDecoder.UndecodableMessage.class, m -> {
            assertThat(m.declaredRecords()).isEqualTo(2);
            assertThat(m.frame()).isEqualTo(unsupported);
            assertThat(m.reason()).contains("0x10");
        });
        assertThat(messages.get(1)).isInstanceOfSatisfying(TeltonikaStreamDecoder.UndecodableMessage.class,
                m -> assertThat(m.declaredRecords()).isEqualTo(1));
        assertThat(messages.get(2)).as("the stream goes on").isInstanceOf(TeltonikaStreamDecoder.AvlMessage.class);
        assertThat(decoder.failure()).isNull();
    }

    @Test
    void aFrameDribbledInByteByByteCostsNoMoreThanItsSize() {
        TeltonikaStreamDecoder decoder = new TeltonikaStreamDecoder();
        decoder.feed(new byte[]{(byte) 0xFF}); // a stray keep-alive byte before the handshake
        decoder.feed(Imei.encodeHandshake("356307042441013"));
        // The largest frame the decoder accepts, one byte per call. With a buffer copied on every call this takes
        // gigabytes of copying; it must take a moment.
        byte[] data = new byte[Frames.MAX_DATA_LENGTH];
        data[0] = 0x10;
        byte[] frame = Frames.wrap(data);
        long started = System.nanoTime();
        List<TeltonikaStreamDecoder.Message> messages = new ArrayList<>();
        for (byte b : frame) {
            messages.addAll(decoder.feed(new byte[]{b}));
        }
        assertThat(messages).hasSize(1);
        assertThat(decoder.pendingBytes()).isZero();
        assertThat(System.nanoTime() - started).as("nanoseconds").isLessThan(2_000_000_000L);
    }

    @Test
    void streamDecoderRejectsAbsurdLengths() {
        TeltonikaStreamDecoder decoder = new TeltonikaStreamDecoder();
        decoder.feed(Imei.encodeHandshake("356307042441013"));
        assertThatThrownBy(() -> decoder.feed(HEX.parseHex("000000007FFFFFFF"))).isInstanceOf(CodecException.class);
    }

    private static void assertMessages(List<TeltonikaStreamDecoder.Message> messages) {
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0)).isEqualTo(new TeltonikaStreamDecoder.ImeiMessage("356307042441013"));
        assertThat(messages.get(1)).isInstanceOfSatisfying(TeltonikaStreamDecoder.AvlMessage.class,
                m -> assertThat(m.packet().codecId()).isEqualTo(CodecIds.CODEC_8));
        assertThat(messages.get(2)).isInstanceOfSatisfying(TeltonikaStreamDecoder.AvlMessage.class,
                m -> assertThat(m.packet().codecId()).isEqualTo(CodecIds.CODEC_8_EXTENDED));
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }
}
