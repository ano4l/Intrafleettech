package com.intrafleettech.codec;

/** Malformed or unsupported data. A server receiving this from a tracker must not acknowledge the frame. */
public class CodecException extends RuntimeException {

    public CodecException(String message) {
        super(message);
    }
}
