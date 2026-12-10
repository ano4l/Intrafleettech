package com.intrafleettech.codec;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Outer TCP framing shared by every Teltonika codec:
 * 4-byte zero preamble, 4-byte data length, data (codec ID .. second count), 4-byte CRC (low 2 bytes used).
 */
public final class Frames {

    /** Teltonika's documented maximum AVL packet is 1,280 bytes; allow headroom but refuse absurd lengths. */
    public static final int MAX_DATA_LENGTH = 64 * 1024;
    public static final int HEADER_LENGTH = 8;
    public static final int CRC_LENGTH = 4;

    private Frames() {
    }

    /** Wraps data (starting at the codec ID) into a full frame with preamble, length and CRC. */
    public static byte[] wrap(byte[] data) {
        ByteBuffer frame = ByteBuffer.allocate(HEADER_LENGTH + data.length + CRC_LENGTH);
        frame.putInt(0);
        frame.putInt(data.length);
        frame.put(data);
        frame.putInt(Crc16.ibm(data));
        return frame.array();
    }

    /**
     * Validates a complete frame and returns its data part (codec ID .. second count).
     *
     * @throws CodecException on a bad preamble, length or CRC
     */
    public static byte[] unwrap(byte[] frame) {
        if (frame.length < HEADER_LENGTH + CRC_LENGTH + 1) {
            throw new CodecException("Frame too short: " + frame.length + " bytes");
        }
        ByteBuffer buffer = ByteBuffer.wrap(frame);
        int preamble = buffer.getInt();
        if (preamble != 0) {
            throw new CodecException("Bad preamble: 0x" + Integer.toHexString(preamble));
        }
        int dataLength = buffer.getInt();
        if (dataLength < 1 || dataLength > MAX_DATA_LENGTH || HEADER_LENGTH + dataLength + CRC_LENGTH != frame.length) {
            throw new CodecException("Bad data length " + dataLength + " for a frame of " + frame.length + " bytes");
        }
        byte[] data = Arrays.copyOfRange(frame, HEADER_LENGTH, HEADER_LENGTH + dataLength);
        buffer.position(HEADER_LENGTH + dataLength);
        int crc = buffer.getInt();
        int expected = Crc16.ibm(data);
        if ((crc & 0xFFFF0000) != 0 || crc != expected) {
            throw new CodecException(String.format("CRC mismatch: frame says 0x%08X, computed 0x%04X", crc, expected));
        }
        return data;
    }
}
