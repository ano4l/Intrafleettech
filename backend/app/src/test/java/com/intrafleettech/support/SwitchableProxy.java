package com.intrafleettech.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A TCP proxy that can be switched off, to make the application look stopped to Traccar: {@link #down()} closes the
 * listening socket (new connections are refused) and cuts every open connection, including requests in flight, as
 * a killed process would. {@link #up()} starts listening again on the same port.
 */
public final class SwitchableProxy implements AutoCloseable {

    private final int listenPort;
    private final int targetPort;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket server;

    public SwitchableProxy(int listenPort, int targetPort) {
        this.listenPort = listenPort;
        this.targetPort = targetPort;
    }

    public synchronized SwitchableProxy up() {
        if (server != null && !server.isClosed()) {
            return this;
        }
        try {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(listenPort));
            server = socket;
            Thread.ofVirtual().name("proxy-accept-" + listenPort).start(() -> accept(socket));
        } catch (IOException e) {
            throw new IllegalStateException("Proxy could not listen on " + listenPort, e);
        }
        return this;
    }

    public synchronized void down() {
        ServerSocket socket = server;
        if (socket != null) {
            closeQuietly(socket);
        }
        open.forEach(SwitchableProxy::closeQuietly);
        open.clear();
    }

    @Override
    public void close() {
        down();
    }

    private void accept(ServerSocket socket) {
        while (!socket.isClosed()) {
            Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                return; // switched off
            }
            try {
                Socket target = new Socket("localhost", targetPort);
                open.add(client);
                open.add(target);
                Thread.ofVirtual().start(() -> pump(client, target));
                Thread.ofVirtual().start(() -> pump(target, client));
            } catch (IOException e) {
                closeQuietly(client);
            }
        }
    }

    private void pump(Socket from, Socket to) {
        try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
            in.transferTo(out);
        } catch (IOException ignored) {
            // connection closed on either side
        } finally {
            closeQuietly(from);
            closeQuietly(to);
            open.remove(from);
            open.remove(to);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // already closed
        }
    }
}
