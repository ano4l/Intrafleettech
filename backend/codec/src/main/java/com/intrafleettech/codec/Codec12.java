package com.intrafleettech.codec;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Codec 12: text commands sent by the server down the tracker's open connection, and the tracker's replies.
 * Data part: codec ID 0x0C, quantity 1, type (0x05 command, 0x06 response), 4-byte size, text, quantity 1.
 */
public final class Codec12 {

    public static final int TYPE_COMMAND = 0x05;
    public static final int TYPE_RESPONSE = 0x06;

    private Codec12() {
    }

    public record Message(int type, String text) {
    }

    public static byte[] encodeCommand(String command) {
        return encode(TYPE_COMMAND, command);
    }

    public static byte[] encodeResponse(String response) {
        return encode(TYPE_RESPONSE, response);
    }

    private static byte[] encode(int type, String text) {
        byte[] payload = text.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer data = ByteBuffer.allocate(1 + 1 + 1 + 4 + payload.length + 1);
        data.put((byte) CodecIds.CODEC_12);
        data.put((byte) 1);
        data.put((byte) type);
        data.putInt(payload.length);
        data.put(payload);
        data.put((byte) 1);
        return Frames.wrap(data.array());
    }

    public static Message decodeFrame(byte[] frame) {
        return decodeData(Frames.unwrap(frame));
    }

    public static Message decodeData(byte[] data) {
        try {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            int codecId = buffer.get() & 0xFF;
            if (codecId != CodecIds.CODEC_12) {
                throw new CodecException("Not a Codec 12 frame: 0x" + Integer.toHexString(codecId));
            }
            int quantity = buffer.get() & 0xFF;
            int type = buffer.get() & 0xFF;
            int size = buffer.getInt();
            if (size < 0 || size > buffer.remaining() - 1) {
                throw new CodecException("Bad Codec 12 size " + size);
            }
            byte[] payload = new byte[size];
            buffer.get(payload);
            int secondQuantity = buffer.get() & 0xFF;
            if (quantity != 1 || secondQuantity != 1 || buffer.hasRemaining()) {
                throw new CodecException("Malformed Codec 12 frame");
            }
            return new Message(type, new String(payload, StandardCharsets.US_ASCII));
        } catch (BufferUnderflowException e) {
            throw new CodecException("Codec 12 frame ends early");
        }
    }
}
