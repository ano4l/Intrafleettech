package com.intrafleettech.codec;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Server-side decoder for the byte stream a tracker sends over TCP. Feed it whatever arrived from the socket;
 * it copes with frames split across reads or several frames in one read.
 *
 * <p>Order on a connection: the IMEI handshake first, then frames. A stray {@code 0xFF} byte before a message is
 * ignored, as Traccar does.
 *
 * <p>Two kinds of bad input, handled differently because the tracker reacts differently:
 * <ul>
 *   <li><b>A broken stream</b> (bad preamble, absurd length, CRC mismatch): {@link CodecException}. Close the
 *       connection without acknowledging; the tracker resends, and the copy will most likely be intact. Messages
 *       decoded earlier in the same call are not lost: they are returned, and the exception is thrown by the next
 *       call (and available from {@link #failure()} at once).</li>
 *   <li><b>An intact frame that cannot be decoded</b> (CRC correct, but an unsupported codec or content that
 *       contradicts itself): an {@link UndecodableMessage}. Resending cannot help, since the tracker would send the
 *       same bytes for ever and nothing behind them would get through. The server should keep the frame for
 *       inspection and acknowledge the declared number of records so the tracker moves on.</li>
 * </ul>
 *
 * <p>The work done per call is proportional to the bytes fed, however a sender slices its frames.
 *
 * <p>Not thread-safe: one instance per connection.
 */
public final class TeltonikaStreamDecoder {

    public sealed interface Message permits ImeiMessage, AvlMessage, CommandResponseMessage, UndecodableMessage {
    }

    public record ImeiMessage(String imei) implements Message {
    }

    /** The server must store {@code packet}'s records, then send {@link AvlCodec#acknowledgement(int)}. */
    public record AvlMessage(AvlPacket packet, byte[] frame) implements Message {
    }

    public record CommandResponseMessage(Codec12.Message response) implements Message {
    }

    /**
     * A frame with a correct CRC whose content could not be decoded.
     *
     * @param declaredRecords the record count in the frame's second byte, to acknowledge with
     */
    public record UndecodableMessage(byte[] frame, int declaredRecords, String reason) implements Message {
    }

    private static final int INITIAL_CAPACITY = 2048;

    /** Pending bytes are {@code buffer[start, end)}. */
    private byte[] buffer = new byte[INITIAL_CAPACITY];
    private int start;
    private int end;
    /** How many pending bytes the message at {@code start} needs before it is worth looking at again. */
    private int needed = 1;
    private boolean imeiReceived;
    private CodecException failure;

    public List<Message> feed(byte[] chunk) {
        return feed(chunk, 0, chunk.length);
    }

    public List<Message> feed(byte[] chunk, int offset, int length) {
        if (failure != null) {
            throw failure;
        }
        append(chunk, offset, length);
        List<Message> messages = new ArrayList<>();
        try {
            while (end - start >= needed) {
                needed = 1;
                int consumed = imeiReceived ? tryFrame(messages) : tryImei(messages);
                if (consumed == 0) {
                    break;
                }
                start += consumed;
            }
        } catch (CodecException e) {
            failure = e;
            if (messages.isEmpty()) {
                throw e;
            }
        }
        if (start == end) {
            start = 0;
            end = 0;
            if (buffer.length > 4 * INITIAL_CAPACITY) {
                buffer = new byte[INITIAL_CAPACITY];
            }
        }
        return messages;
    }

    /** The error that ended this stream, if any. After it, every further {@link #feed} throws it. */
    public CodecException failure() {
        return failure;
    }

    /** Bytes received but not yet forming a complete message. */
    public int pendingBytes() {
        return end - start;
    }

    private void append(byte[] chunk, int offset, int length) {
        if (end + length > buffer.length) {
            int pending = end - start;
            if (pending + length > buffer.length) {
                byte[] larger = new byte[Math.max(buffer.length * 2, pending + length)];
                System.arraycopy(buffer, start, larger, 0, pending);
                buffer = larger;
            } else {
                System.arraycopy(buffer, start, buffer, 0, pending);
            }
            start = 0;
            end = pending;
        }
        System.arraycopy(chunk, offset, buffer, end, length);
        end += length;
    }

    private int tryImei(List<Message> messages) {
        if ((buffer[start] & 0xFF) == 0xFF) {
            return 1;
        }
        if (end - start < 2) {
            needed = 2;
            return 0;
        }
        int length = ((buffer[start] & 0xFF) << 8) | (buffer[start + 1] & 0xFF);
        if (length != 15) {
            throw new CodecException("Bad IMEI length " + length);
        }
        if (end - start < 2 + length) {
            needed = 2 + length;
            return 0;
        }
        String imei = new String(buffer, start + 2, length, StandardCharsets.US_ASCII);
        if (!imei.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new CodecException("IMEI is not numeric");
        }
        imeiReceived = true;
        messages.add(new ImeiMessage(imei));
        return 2 + length;
    }

    private int tryFrame(List<Message> messages) {
        if ((buffer[start] & 0xFF) == 0xFF) {
            return 1;
        }
        int available = end - start;
        if (available < Frames.HEADER_LENGTH) {
            needed = Frames.HEADER_LENGTH;
            return 0;
        }
        ByteBuffer header = ByteBuffer.wrap(buffer, start, Frames.HEADER_LENGTH);
        int preamble = header.getInt();
        if (preamble != 0) {
            throw new CodecException("Bad preamble: 0x" + Integer.toHexString(preamble));
        }
        int dataLength = header.getInt();
        if (dataLength < 1 || dataLength > Frames.MAX_DATA_LENGTH) {
            throw new CodecException("Bad data length " + dataLength);
        }
        int frameLength = Frames.HEADER_LENGTH + dataLength + Frames.CRC_LENGTH;
        if (available < frameLength) {
            needed = frameLength;
            return 0;
        }
        byte[] frame = Arrays.copyOfRange(buffer, start, start + frameLength);
        byte[] data = Frames.unwrap(frame); // throws on a CRC mismatch: the stream is broken
        int codecId = data[0] & 0xFF;
        try {
            if (CodecIds.isAvl(codecId)) {
                messages.add(new AvlMessage(AvlCodec.decodeData(data), frame));
            } else if (codecId == CodecIds.CODEC_12) {
                messages.add(new CommandResponseMessage(Codec12.decodeData(data)));
            } else {
                throw new CodecException("Unsupported codec 0x" + Integer.toHexString(codecId));
            }
        } catch (CodecException e) {
            // The bytes arrived as the tracker sent them; it is their content we cannot use.
            messages.add(new UndecodableMessage(frame, data.length > 1 ? data[1] & 0xFF : 0, e.getMessage()));
        }
        return frameLength;
    }
}
