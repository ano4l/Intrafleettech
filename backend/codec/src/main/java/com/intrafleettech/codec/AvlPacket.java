package com.intrafleettech.codec;

import java.util.List;

/** A data packet: one codec and one or more records. The server acknowledges it with the record count. */
public record AvlPacket(int codecId, List<AvlRecord> records) {

    public AvlPacket {
        if (!CodecIds.isAvl(codecId)) {
            throw new IllegalArgumentException("Not an AVL codec: 0x" + Integer.toHexString(codecId));
        }
        records = List.copyOf(records);
        if (records.isEmpty() || records.size() > 255) {
            throw new IllegalArgumentException("A packet carries 1 to 255 records, got " + records.size());
        }
    }
}
