package com.intrafleettech.codec;

/** Codec identifiers carried in the first data byte of a Teltonika frame. */
public final class CodecIds {

    public static final int CODEC_8 = 0x08;
    public static final int CODEC_8_EXTENDED = 0x8E;
    public static final int CODEC_12 = 0x0C;

    private CodecIds() {
    }

    public static boolean isAvl(int codecId) {
        return codecId == CODEC_8 || codecId == CODEC_8_EXTENDED;
    }
}
