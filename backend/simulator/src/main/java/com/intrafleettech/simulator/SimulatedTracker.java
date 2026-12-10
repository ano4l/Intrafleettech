package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlCodec;
import com.intrafleettech.codec.AvlPacket;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.Codec12;
import com.intrafleettech.codec.CodecException;
import com.intrafleettech.codec.CodecIds;
import com.intrafleettech.codec.Frames;
import com.intrafleettech.codec.Imei;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A fake Teltonika tracker speaking the TCP protocol to a server: IMEI handshake, Codec 8 Extended data packets
 * with record-count acknowledgements, and Codec 12 commands sent by the server down the same connection.
 *
 * <p>Protocol notes:
 * <ul>
 *   <li>An acknowledgement that differs from the record count makes the tracker resend the identical packet, up to
 *       {@link #MAX_RESENDS} times; then {@link #send} throws {@link IOException}.</li>
 *   <li>While waiting for an acknowledgement, 4 zero bytes are taken to be the preamble of a Codec 12 command frame
 *       (as on a real device). Consequence: a server acknowledging 0 records is indistinguishable from a command
 *       preamble, and the tracker will wait for the rest of the "frame" until the read timeout.</li>
 * </ul>
 *
 * <p>All I/O methods are synchronized; one connection per instance.
 */
public final class SimulatedTracker implements AutoCloseable {

    /** Resends after a wrong acknowledgement before {@link #send} gives up. */
    public static final int MAX_RESENDS = 3;
    /** Codec 8 Extended carries at most 255 records per packet (1-byte record count). */
    public static final int MAX_RECORDS_PER_PACKET = 255;

    private final String imei;
    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final int timeoutMillis;
    private final boolean accepted;
    private final List<String> receivedCommands = new CopyOnWriteArrayList<>();
    private volatile boolean broken;

    private SimulatedTracker(String imei, Socket socket, int timeoutMillis, boolean accepted) throws IOException {
        this.imei = imei;
        this.socket = socket;
        this.in = new DataInputStream(socket.getInputStream());
        this.out = socket.getOutputStream();
        this.timeoutMillis = timeoutMillis;
        this.accepted = accepted;
    }

    /**
     * Opens a TCP connection, sends the IMEI handshake and reads the server's accept (0x01) / reject (0x00) byte.
     * A rejected tracker is returned with {@link #accepted()} false and its socket closed.
     *
     * @param imei    15 digits (the Luhn check digit is not enforced, so servers' own validation can be tested)
     * @param timeout connect timeout and socket read timeout
     * @throws IOException if the connection fails or the server closes it / times out during the handshake
     */
    public static SimulatedTracker connect(String host, int port, String imei, Duration timeout) throws IOException {
        if (imei == null || imei.length() != 15 || !imei.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("IMEI must be 15 digits: " + imei);
        }
        int timeoutMillis = (int) Math.max(1, Math.min(Integer.MAX_VALUE, timeout.toMillis()));
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            socket.setSoTimeout(timeoutMillis);
            socket.getOutputStream().write(Imei.encodeHandshake(imei));
            socket.getOutputStream().flush();
            int reply = socket.getInputStream().read();
            if (reply < 0) {
                throw new EOFException("Server closed the connection during the IMEI handshake");
            }
            boolean accepted = reply == Imei.ACCEPT;
            SimulatedTracker tracker = new SimulatedTracker(imei, socket, timeoutMillis, accepted);
            if (!accepted) {
                socket.close();
            }
            return tracker;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    public String imei() {
        return imei;
    }

    /** True if the server accepted the IMEI. */
    public boolean accepted() {
        return accepted;
    }

    /** True while the socket is open and no read/write has failed. */
    public boolean isConnected() {
        return !broken && socket.isConnected() && !socket.isClosed();
    }

    /** Codec 12 commands received so far, in arrival order (a snapshot). */
    public List<String> receivedCommands() {
        return List.copyOf(receivedCommands);
    }

    /**
     * Sends {@code records} as ONE Codec 8 Extended packet and returns the server's acknowledgement (the number of
     * records it accepted). If the acknowledgement differs from the record count, resends the identical packet up to
     * {@link #MAX_RESENDS} times, then throws.
     *
     * @throws IllegalStateException    if the IMEI was rejected
     * @throws IllegalArgumentException if {@code records} is empty or has more than 255 records
     * @throws IOException              on I/O failure, timeout, a malformed server frame, or repeated wrong acks
     */
    public synchronized int send(List<AvlRecord> records) throws IOException {
        checkUsable();
        return sendFrame(encode(records), records.size());
    }

    /**
     * Sends the packet, waits for a correct acknowledgement, then sends the byte-identical packet again (as a
     * tracker does when the first acknowledgement was lost) and waits for its acknowledgement too.
     */
    public synchronized void sendTwice(List<AvlRecord> records) throws IOException {
        checkUsable();
        byte[] frame = encode(records);
        sendFrame(frame, records.size());
        sendFrame(frame, records.size());
    }

    /** Sends {@code records} in order, in packets of at most {@code perPacket} records (1..255). */
    public synchronized void sendAll(List<AvlRecord> records, int perPacket) throws IOException {
        if (perPacket < 1 || perPacket > MAX_RECORDS_PER_PACKET) {
            throw new IllegalArgumentException("perPacket must be 1..255, was " + perPacket);
        }
        checkUsable();
        for (int from = 0; from < records.size(); from += perPacket) {
            send(records.subList(from, Math.min(records.size(), from + perPacket)));
        }
    }

    /**
     * Waits up to {@code maxWait} for Codec 12 commands the server sends while the tracker is idle, answers each,
     * and returns how many were handled. Returns once no further byte arrives within {@code maxWait}.
     */
    public synchronized int pollCommands(Duration maxWait) throws IOException {
        checkUsable();
        int handled = 0;
        int wait = (int) Math.max(1, Math.min(Integer.MAX_VALUE, maxWait.toMillis()));
        while (true) {
            int first;
            socket.setSoTimeout(wait);
            try {
                first = in.read();
            } catch (SocketTimeoutException e) {
                return handled;
            } finally {
                socket.setSoTimeout(timeoutMillis);
            }
            if (first < 0) {
                broken = true;
                throw new EOFException("Server closed the connection");
            }
            byte[] rest = readFully(3);
            if (first != 0 || rest[0] != 0 || rest[1] != 0 || rest[2] != 0) {
                broken = true;
                throw new IOException("Unexpected data from server while idle");
            }
            handleCommandFrame();
            handled++;
        }
    }

    @Override
    public void close() {
        closeQuietly(socket);
    }

    // ------------------------------------------------------------------------------------------- internals

    private byte[] encode(List<AvlRecord> records) {
        if (records.isEmpty() || records.size() > MAX_RECORDS_PER_PACKET) {
            throw new IllegalArgumentException("A packet carries 1 to 255 records, got " + records.size());
        }
        return AvlCodec.encodeFrame(new AvlPacket(CodecIds.CODEC_8_EXTENDED, records));
    }

    private int sendFrame(byte[] frame, int count) throws IOException {
        checkUsable();
        int ack = -1;
        for (int attempt = 0; attempt <= MAX_RESENDS; attempt++) {
            write(frame);
            ack = readAck();
            if (ack == count) {
                return ack;
            }
        }
        throw new IOException("Server acknowledged " + ack + " instead of " + count + " records after "
                + (MAX_RESENDS + 1) + " attempts (IMEI " + imei + ")");
    }

    private void checkUsable() throws IOException {
        if (!accepted) {
            throw new IllegalStateException("The server rejected IMEI " + imei);
        }
        if (!isConnected()) {
            throw new IOException("Not connected (IMEI " + imei + ")");
        }
    }

    private void write(byte[] bytes) throws IOException {
        try {
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            broken = true;
            throw e;
        }
    }

    /** Reads the 4-byte acknowledgement, answering any Codec 12 commands that arrive first. */
    private int readAck() throws IOException {
        while (true) {
            byte[] head = readFully(4);
            int value = ByteBuffer.wrap(head).getInt();
            if (value != 0) {
                return value;
            }
            handleCommandFrame();
        }
    }

    /** Reads the rest of a Codec 12 frame whose 4-byte zero preamble has been consumed, and replies. */
    private void handleCommandFrame() throws IOException {
        int length = ByteBuffer.wrap(readFully(4)).getInt();
        if (length < 1 || length > Frames.MAX_DATA_LENGTH) {
            broken = true;
            throw new IOException("Bad frame length from server: " + length);
        }
        byte[] body = readFully(length + Frames.CRC_LENGTH);
        byte[] frame = ByteBuffer.allocate(Frames.HEADER_LENGTH + body.length).putInt(0).putInt(length).put(body).array();
        Codec12.Message message;
        try {
            message = Codec12.decodeFrame(frame);
        } catch (CodecException e) {
            broken = true;
            throw new IOException("Malformed frame from server: " + e.getMessage(), e);
        }
        if (message.type() == Codec12.TYPE_COMMAND) {
            receivedCommands.add(message.text());
            write(Codec12.encodeResponse("SIM " + message.text()));
        }
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buffer = new byte[n];
        try {
            in.readFully(buffer);
        } catch (IOException e) {
            broken = true;
            if (e instanceof EOFException) {
                throw new EOFException("Server closed the connection (IMEI " + imei + ")");
            }
            throw e;
        }
        return buffer;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }

    @Override
    public String toString() {
        return "SimulatedTracker[" + imei + (accepted ? "" : ", rejected") + (isConnected() ? "" : ", closed") + "]";
    }
}
