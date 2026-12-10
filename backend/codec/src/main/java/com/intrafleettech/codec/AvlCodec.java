package com.intrafleettech.codec;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Codec 8 and Codec 8 Extended data packets.
 *
 * <p>Differences: Codec 8 uses 1-byte event IDs, counts and AVL IDs, so it cannot carry AVL IDs above 255.
 * Codec 8 Extended uses 2 bytes for each and adds a variable-length group.
 */
public final class AvlCodec {

    private static final int[] FIXED_SIZES = {1, 2, 4, 8};

    private AvlCodec() {
    }

    // ------------------------------------------------------------------ encode

    /** Full frame: preamble, length, data, CRC. */
    public static byte[] encodeFrame(AvlPacket packet) {
        return Frames.wrap(encodeData(packet));
    }

    /** Data part only: codec ID, count, records, count. */
    public static byte[] encodeData(AvlPacket packet) {
        boolean extended = packet.codecId() == CodecIds.CODEC_8_EXTENDED;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(packet.codecId());
        out.write(packet.records().size());
        for (AvlRecord record : packet.records()) {
            writeRecord(out, record, extended);
        }
        out.write(packet.records().size());
        return out.toByteArray();
    }

    private static void writeRecord(ByteArrayOutputStream out, AvlRecord record, boolean extended) {
        ByteBuffer gps = ByteBuffer.allocate(8 + 1 + 15);
        gps.putLong(record.timestampMillis());
        gps.put((byte) record.priority());
        gps.putInt(record.longitude());
        gps.putInt(record.latitude());
        gps.putShort((short) record.altitude());
        gps.putShort((short) record.angle());
        gps.put((byte) record.satellites());
        gps.putShort((short) record.speed());
        out.writeBytes(gps.array());

        int idWidth = extended ? 2 : 1;
        if (!extended) {
            for (IoElement element : record.io()) {
                if (element.variableLength()) {
                    throw new CodecException("Codec 8 cannot carry variable-length reading " + element.id());
                }
                if (element.id() > 0xFF) {
                    throw new CodecException("Codec 8 cannot carry AVL ID " + element.id() + " (above 255)");
                }
            }
            if (record.eventIoId() > 0xFF) {
                throw new CodecException("Codec 8 cannot carry event ID " + record.eventIoId());
            }
        }
        writeNumber(out, record.eventIoId(), idWidth);
        writeNumber(out, record.io().size(), idWidth);
        for (int size : FIXED_SIZES) {
            List<IoElement> group = record.io().stream()
                    .filter(element -> !element.variableLength() && element.length() == size)
                    .toList();
            writeNumber(out, group.size(), idWidth);
            for (IoElement element : group) {
                writeNumber(out, element.id(), idWidth);
                out.writeBytes(element.value());
            }
        }
        if (extended) {
            List<IoElement> variable = record.io().stream().filter(IoElement::variableLength).toList();
            writeNumber(out, variable.size(), 2);
            for (IoElement element : variable) {
                writeNumber(out, element.id(), 2);
                writeNumber(out, element.length(), 2);
                out.writeBytes(element.value());
            }
        }
    }

    private static void writeNumber(ByteArrayOutputStream out, int value, int width) {
        if (width == 1) {
            if (value > 0xFF) {
                throw new CodecException("Value " + value + " does not fit in 1 byte");
            }
            out.write(value);
        } else {
            if (value > 0xFFFF) {
                throw new CodecException("Value " + value + " does not fit in 2 bytes");
            }
            out.write(value >>> 8);
            out.write(value);
        }
    }

    // ------------------------------------------------------------------ decode

    /** Validates and decodes a full frame. */
    public static AvlPacket decodeFrame(byte[] frame) {
        return decodeData(Frames.unwrap(frame));
    }

    /** Decodes the data part (codec ID .. second count). */
    public static AvlPacket decodeData(byte[] data) {
        try {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            int codecId = buffer.get() & 0xFF;
            if (!CodecIds.isAvl(codecId)) {
                throw new CodecException("Unsupported AVL codec 0x" + Integer.toHexString(codecId));
            }
            boolean extended = codecId == CodecIds.CODEC_8_EXTENDED;
            int count = buffer.get() & 0xFF;
            if (count == 0) {
                throw new CodecException("Packet declares zero records");
            }
            List<AvlRecord> records = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                records.add(readRecord(buffer, extended));
            }
            int secondCount = buffer.get() & 0xFF;
            if (secondCount != count) {
                throw new CodecException("Record counts differ: " + count + " and " + secondCount);
            }
            if (buffer.hasRemaining()) {
                throw new CodecException(buffer.remaining() + " unexpected bytes after the second record count");
            }
            return new AvlPacket(codecId, records);
        } catch (BufferUnderflowException e) {
            throw new CodecException("Packet ends before its declared content");
        }
    }

    /** No tracker sends anywhere near this many readings in one record (Codec 8 cannot carry more than 255). */
    public static final int MAX_IO_ELEMENTS = 1024;

    private static AvlRecord readRecord(ByteBuffer buffer, boolean extended) {
        long timestamp = buffer.getLong();
        int priority = buffer.get() & 0xFF;
        int longitude = buffer.getInt();
        int latitude = buffer.getInt();
        int altitude = buffer.getShort();
        int angle = buffer.getShort() & 0xFFFF;
        int satellites = buffer.get() & 0xFF;
        int speed = buffer.getShort() & 0xFFFF;
        int eventIoId = readNumber(buffer, extended);
        int total = readNumber(buffer, extended);
        // Sizes come from the sender: nothing is allocated for content the packet does not actually carry.
        if (total > MAX_IO_ELEMENTS) {
            throw new CodecException("Record declares " + total + " readings; at most " + MAX_IO_ELEMENTS + " are accepted");
        }
        List<IoElement> io = new ArrayList<>(Math.min(total, buffer.remaining()));
        for (int size : FIXED_SIZES) {
            int groupCount = readNumber(buffer, extended);
            if ((long) groupCount * size > buffer.remaining() || io.size() + groupCount > total) {
                throw new CodecException("Record declares more readings than it carries");
            }
            for (int i = 0; i < groupCount; i++) {
                int id = readNumber(buffer, extended);
                byte[] value = new byte[size];
                buffer.get(value);
                io.add(new IoElement(id, value, false));
            }
        }
        if (extended) {
            int variableCount = buffer.getShort() & 0xFFFF;
            if (io.size() + variableCount > total) {
                throw new CodecException("Record declares more readings than it carries");
            }
            for (int i = 0; i < variableCount; i++) {
                int id = buffer.getShort() & 0xFFFF;
                int length = buffer.getShort() & 0xFFFF;
                if (length > buffer.remaining()) {
                    throw new CodecException("Reading " + id + " declares " + length + " bytes; the packet ends before that");
                }
                byte[] value = new byte[length];
                buffer.get(value);
                io.add(new IoElement(id, value, true));
            }
        }
        if (io.size() != total) {
            throw new CodecException("Record declares " + total + " readings but carries " + io.size());
        }
        return new AvlRecord(timestamp, priority, longitude, latitude, altitude, angle, satellites, speed, eventIoId, io);
    }

    private static int readNumber(ByteBuffer buffer, boolean twoBytes) {
        return twoBytes ? buffer.getShort() & 0xFFFF : buffer.get() & 0xFF;
    }

    /** The 4-byte acknowledgement the server must send: the record count, big-endian. */
    public static byte[] acknowledgement(int recordCount) {
        return ByteBuffer.allocate(4).putInt(recordCount).array();
    }
}
