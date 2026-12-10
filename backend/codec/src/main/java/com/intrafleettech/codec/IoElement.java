package com.intrafleettech.codec;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * One numbered reading (Teltonika "AVL ID") inside a record, kept as raw big-endian bytes.
 *
 * @param id               AVL ID
 * @param value            raw value bytes, big-endian as sent on the wire
 * @param variableLength   true when carried in the Codec 8 Extended variable-length group
 */
public record IoElement(int id, byte[] value, boolean variableLength) {

    public IoElement {
        if (id < 0 || id > 0xFFFF) {
            throw new IllegalArgumentException("AVL ID out of range: " + id);
        }
        value = value.clone();
        if (!variableLength && !isFixedSize(value.length)) {
            throw new IllegalArgumentException("Fixed-size reading must be 1, 2, 4 or 8 bytes, was " + value.length);
        }
    }

    public static IoElement ofUnsigned(int id, int size, long value) {
        byte[] bytes = new byte[size];
        for (int i = size - 1; i >= 0; i--) {
            bytes[i] = (byte) value;
            value >>>= 8;
        }
        return new IoElement(id, bytes, false);
    }

    public static IoElement ofVariable(int id, byte[] value) {
        return new IoElement(id, value, true);
    }

    static boolean isFixedSize(int length) {
        return length == 1 || length == 2 || length == 4 || length == 8;
    }

    @Override
    public byte[] value() {
        return value.clone();
    }

    public int length() {
        return value.length;
    }

    /** Value as an unsigned number (8-byte values are returned as the raw 64-bit pattern). */
    public long unsignedValue() {
        long result = 0;
        for (byte b : value) {
            result = (result << 8) | (b & 0xFF);
        }
        return result;
    }

    /** Value as a two's-complement signed number of its own width. */
    public long signedValue() {
        long unsigned = unsignedValue();
        int bits = value.length * 8;
        if (bits >= 64) {
            return unsigned;
        }
        long signBit = 1L << (bits - 1);
        return (unsigned ^ signBit) - signBit;
    }

    public String hex() {
        return HexFormat.of().withUpperCase().formatHex(value);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IoElement that
                && id == that.id
                && variableLength == that.variableLength
                && Arrays.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * id + Arrays.hashCode(value)) + Boolean.hashCode(variableLength);
    }

    @Override
    public String toString() {
        return "IoElement[id=" + id + ", value=" + hex() + (variableLength ? ", variable" : "") + "]";
    }
}
