package com.intrafleettech.simulator;

import com.intrafleettech.codec.AvlCodec;
import com.intrafleettech.codec.AvlPacket;
import com.intrafleettech.codec.AvlRecord;
import com.intrafleettech.codec.Codec12;
import com.intrafleettech.codec.Imei;
import com.intrafleettech.codec.TeltonikaStreamDecoder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** In-process Teltonika server for tests, driven by the codec's {@link TeltonikaStreamDecoder}. */
final class FakeServer implements AutoCloseable {

    final List<String> imeis = new CopyOnWriteArrayList<>();
    final List<AvlPacket> packets = new CopyOnWriteArrayList<>();
    final List<byte[]> frames = new CopyOnWriteArrayList<>();
    final List<String> commandResponses = new CopyOnWriteArrayList<>();
    final List<Throwable> errors = new CopyOnWriteArrayList<>();

    /** Reply to the handshake with accept (true) or reject (false). */
    volatile boolean accept = true;
    /** Number of upcoming packets to acknowledge with a wrong count (record count + 1). */
    final AtomicInteger wrongAcks = new AtomicInteger();
    /** Commands to send before the acknowledgement of the next packet (one per packet). */
    final List<String> commandsBeforeAck = new CopyOnWriteArrayList<>();
    /** Close the connection instead of acknowledging the next data packet. */
    volatile boolean dropOnPacket;

    private final ServerSocket serverSocket;
    private final Thread acceptor;
    private volatile OutputStream currentOut;

    FakeServer() throws IOException {
        serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        acceptor = Thread.ofPlatform().daemon().name("fake-server").start(this::acceptLoop);
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    List<AvlRecord> records() {
        List<AvlRecord> all = new ArrayList<>();
        packets.forEach(p -> all.addAll(p.records()));
        return all;
    }

    List<Integer> packetSizes() {
        return packets.stream().map(p -> p.records().size()).toList();
    }

    /** Sends a Codec 12 command down the current connection right now. */
    void sendCommandNow(String command) throws IOException {
        OutputStream out = currentOut;
        synchronized (out) {
            out.write(Codec12.encodeCommand(command));
            out.flush();
        }
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                Thread.ofPlatform().daemon().start(() -> serve(socket));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            currentOut = out;
            TeltonikaStreamDecoder decoder = new TeltonikaStreamDecoder();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                for (TeltonikaStreamDecoder.Message message : decoder.feed(buffer, 0, n)) {
                    if (dropOnPacket && message instanceof TeltonikaStreamDecoder.AvlMessage) {
                        return;
                    }
                    synchronized (out) {
                        handle(message, out);
                    }
                    if (socket.isClosed()) {
                        return;
                    }
                }
                if (!accept) {
                    return;
                }
            }
        } catch (Throwable e) {
            if (!serverSocket.isClosed()) {
                errors.add(e);
            }
        }
    }

    private void handle(TeltonikaStreamDecoder.Message message, OutputStream out) throws IOException {
        switch (message) {
            case TeltonikaStreamDecoder.ImeiMessage imei -> {
                imeis.add(imei.imei());
                out.write(accept ? Imei.ACCEPT : Imei.REJECT);
            }
            case TeltonikaStreamDecoder.AvlMessage avl -> {
                packets.add(avl.packet());
                frames.add(avl.frame());
                int count = avl.packet().records().size();
                if (!commandsBeforeAck.isEmpty()) {
                    out.write(Codec12.encodeCommand(commandsBeforeAck.remove(0)));
                }
                boolean wrong = wrongAcks.getAndUpdate(v -> Math.max(0, v - 1)) > 0;
                out.write(AvlCodec.acknowledgement(wrong ? count + 1 : count));
            }
            case TeltonikaStreamDecoder.CommandResponseMessage response -> commandResponses.add(response.response().text());
            // Intact but unreadable: acknowledge, so the tracker does not send the same bytes for ever.
            case TeltonikaStreamDecoder.UndecodableMessage unreadable -> {
                frames.add(unreadable.frame());
                out.write(AvlCodec.acknowledgement(unreadable.declaredRecords()));
            }
        }
        out.flush();
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not met within 5 s");
            }
            Thread.sleep(5);
        }
    }

    @Override
    public void close() throws IOException {
        serverSocket.close();
        acceptor.interrupt();
    }
}
