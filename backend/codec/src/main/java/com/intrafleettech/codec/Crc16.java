package com.intrafleettech.codec;

/**
 * CRC-16/IBM (also called CRC-16/ARC): polynomial 0x8005 reflected (0xA001), initial value 0, no final XOR.
 * Teltonika computes it over the bytes from the codec ID up to and including the second record count.
 */
public final class Crc16 {

    private Crc16() {
    }

    public static int ibm(byte[] data, int offset, int length) {
        int crc = 0;
        for (int i = offset; i < offset + length; i++) {
            crc ^= data[i] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 1) != 0) {
                    crc = (crc >>> 1) ^ 0xA001;
                } else {
                    crc >>>= 1;
                }
            }
        }
        return crc & 0xFFFF;
    }

    public static int ibm(byte[] data) {
        return ibm(data, 0, data.length);
    }
}
