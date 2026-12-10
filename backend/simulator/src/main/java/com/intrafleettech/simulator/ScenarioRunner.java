package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlRecord;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Sends a list of records through a {@link SimulatedTracker}, optionally paced to the records' timestamps, with
 * duplicate packets and an offline/backlog stretch.
 *
 * <p>Pacing: with {@code speedup > 0} each record is sent when {@code (recordTime - firstRecordTime) / speedup}
 * of wall time has passed since the run started ({@code 1} = real time, {@code 60} = an hour per minute). Gaps
 * between consecutive records count for at most {@link #MAX_PACED_GAP} so a far-future record does not stall the
 * run. With {@code speedup <= 0} records are sent as fast as the server acknowledges them.
 *
 * <p>Offline: when {@code offlineMinutes > 0}, the outage starts at record index {@code offlineAfterRecords}
 * (that many records are handled normally first) and lasts until a record dated at least {@code offlineMinutes}
 * after the first outage record. Records generated during the outage (plus any not yet sent from a partly-filled
 * packet) are buffered, then flushed oldest first in packets of up to {@link #BACKLOG_PACKET} records before the
 * first post-outage record is handled. The TCP connection stays open during the outage.
 */
public final class ScenarioRunner {

    /** Packet size used to flush a backlog. */
    public static final int BACKLOG_PACKET = 50;
    /** Default packet size when unpaced. */
    public static final int UNPACED_PACKET = 50;
    /** Longest gap between two records honoured by pacing. */
    public static final Duration MAX_PACED_GAP = Duration.ofHours(1);

    /**
     * @param speedup             pacing factor; {@code <= 0} sends as fast as possible
     * @param perPacket           records per packet (1..255); {@code <= 0} means the default: 1 when paced,
     *                            {@value #UNPACED_PACKET} when unpaced
     * @param duplicateEvery      every n-th packet is sent twice ({@link SimulatedTracker#sendTwice}); {@code <= 0}
     *                            for none
     * @param offlineAfterRecords index of the first record generated while offline
     * @param offlineMinutes      length of the outage in record time; {@code <= 0} for no outage
     */
    public record RunOptions(double speedup, int perPacket, int duplicateEvery, int offlineAfterRecords,
                             int offlineMinutes) {

        public RunOptions {
            if (perPacket > SimulatedTracker.MAX_RECORDS_PER_PACKET) {
                throw new IllegalArgumentException("perPacket must be at most 255");
            }
            if (offlineAfterRecords < 0) {
                throw new IllegalArgumentException("offlineAfterRecords must be >= 0");
            }
        }

        /** Unpaced, default packet size, no duplicates, no outage. */
        public static RunOptions defaults() {
            return new RunOptions(0, 0, 0, 0, 0);
        }

        public RunOptions withSpeedup(double value) {
            return new RunOptions(value, perPacket, duplicateEvery, offlineAfterRecords, offlineMinutes);
        }

        public RunOptions withPerPacket(int value) {
            return new RunOptions(speedup, value, duplicateEvery, offlineAfterRecords, offlineMinutes);
        }

        public RunOptions withDuplicateEvery(int value) {
            return new RunOptions(speedup, perPacket, value, offlineAfterRecords, offlineMinutes);
        }

        public RunOptions withOffline(int afterRecords, int minutes) {
            return new RunOptions(speedup, perPacket, duplicateEvery, afterRecords, minutes);
        }

        public boolean paced() {
            return speedup > 0;
        }

        public int effectivePerPacket() {
            return perPacket > 0 ? perPacket : (paced() ? 1 : UNPACED_PACKET);
        }

        public boolean offline() {
            return offlineMinutes > 0;
        }
    }

    /**
     * @param recordsSent    distinct records delivered (each counted once, even if its packet was duplicated)
     * @param packetsSent    distinct packets delivered (duplicate sends not counted)
     * @param duplicatesSent extra, byte-identical packets sent by {@link SimulatedTracker#sendTwice}
     */
    public record RunReport(int recordsSent, int packetsSent, int duplicatesSent) {
    }

    private final SimulatedTracker tracker;
    private final RunOptions options;
    private int records;
    private int packets;
    private int duplicates;

    private ScenarioRunner(SimulatedTracker tracker, RunOptions options) {
        this.tracker = tracker;
        this.options = options;
    }

    /** Sends {@code records} (assumed ordered by time) and returns what was sent. */
    public static RunReport run(SimulatedTracker tracker, List<AvlRecord> records, RunOptions options)
            throws IOException, InterruptedException {
        ScenarioRunner runner = new ScenarioRunner(tracker, options == null ? RunOptions.defaults() : options);
        runner.execute(records);
        return new RunReport(runner.records, runner.packets, runner.duplicates);
    }

    private void execute(List<AvlRecord> all) throws IOException, InterruptedException {
        int perPacket = options.effectivePerPacket();
        List<AvlRecord> pending = new ArrayList<>(perPacket);
        List<AvlRecord> backlog = new ArrayList<>();
        boolean outageStarted = false;
        boolean outageOver = false;
        long outageEndMillis = Long.MAX_VALUE;

        long wallStart = System.nanoTime();
        long virtualMillis = 0;
        long previousMillis = all.isEmpty() ? 0 : all.get(0).timestampMillis();

        for (int i = 0; i < all.size(); i++) {
            AvlRecord record = all.get(i);
            if (options.paced()) {
                long gap = Math.max(0, record.timestampMillis() - previousMillis);
                virtualMillis += Math.min(gap, MAX_PACED_GAP.toMillis());
                previousMillis = record.timestampMillis();
                sleepUntil(wallStart + (long) (virtualMillis * 1_000_000.0 / options.speedup()));
            }

            if (options.offline() && !outageStarted && i == options.offlineAfterRecords()) {
                outageStarted = true;
                outageEndMillis = record.timestampMillis() + Duration.ofMinutes(options.offlineMinutes()).toMillis();
                backlog.addAll(pending); // not yet sent when the connection dropped
                pending.clear();
            }
            if (outageStarted && !outageOver) {
                if (record.timestampMillis() < outageEndMillis) {
                    backlog.add(record);
                    continue;
                }
                outageOver = true;
                flushBacklog(backlog);
            }

            pending.add(record);
            if (pending.size() >= perPacket) {
                sendPacket(pending);
                pending.clear();
            }
        }
        // Outage still running when the records ran out: the tracker reconnects and flushes afterwards.
        flushBacklog(backlog);
        if (!pending.isEmpty()) {
            sendPacket(pending);
            pending.clear();
        }
    }

    private void flushBacklog(List<AvlRecord> backlog) throws IOException {
        for (int from = 0; from < backlog.size(); from += BACKLOG_PACKET) {
            sendPacket(backlog.subList(from, Math.min(backlog.size(), from + BACKLOG_PACKET)));
        }
        backlog.clear();
    }

    private void sendPacket(List<AvlRecord> packet) throws IOException {
        List<AvlRecord> copy = List.copyOf(packet);
        packets++;
        if (options.duplicateEvery() > 0 && packets % options.duplicateEvery() == 0) {
            tracker.sendTwice(copy);
            duplicates++;
        } else {
            tracker.send(copy);
        }
        records += copy.size();
    }

    private static void sleepUntil(long nanoDeadline) throws InterruptedException {
        long remaining = nanoDeadline - System.nanoTime();
        if (remaining > 0) {
            Thread.sleep(Duration.ofNanos(remaining));
        }
    }
}
