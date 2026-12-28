package dev.vaultrail.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Sits between the service and Redis, so a test can cut the line or make it hang. */
public final class TcpProxy implements AutoCloseable {
    private final int port;
    private final String targetHost;
    private final int targetPort;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket server;
    private volatile boolean hanging;

    public TcpProxy(String targetHost, int targetPort) {
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.server = listen(0);
        this.port = server.getLocalPort();
        accept();
    }

    public int port() {
        return port;
    }

    /** Like a stopped server: open connections break and new ones are refused. */
    public void stop() {
        closeQuietly(server);
        open.forEach(TcpProxy::closeQuietly);
        open.clear();
    }

    /** Like a frozen server: connections stay open and nothing is answered. */
    public void hang() {
        hanging = true;
    }

    public void restore() {
        hanging = false;
        if (server.isClosed()) {
            server = listen(port);
            accept();
        } else {
            // What was swallowed while hanging is lost, so those connections are of no use.
            open.forEach(TcpProxy::closeQuietly);
            open.clear();
        }
    }

    @Override
    public void close() {
        stop();
    }

    private static ServerSocket listen(int port) {
        try {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            return socket;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void accept() {
        ServerSocket current = server;
        Thread.ofVirtual().start(() -> {
            while (!current.isClosed()) {
                try {
                    Socket client = current.accept();
                    Socket target = new Socket(targetHost, targetPort);
                    open.add(client);
                    open.add(target);
                    copy(client, target);
                    copy(target, client);
                } catch (IOException e) {
                    // The listener was closed by stop().
                }
            }
        });
    }

    private void copy(Socket from, Socket to) {
        Thread.ofVirtual().start(() -> {
            byte[] buffer = new byte[8192];
            try {
                for (int n; (n = from.getInputStream().read(buffer)) >= 0; ) {
                    if (!hanging) {
                        to.getOutputStream().write(buffer, 0, n);
                    }
                }
            } catch (IOException e) {
                // One side is gone; the finally block tells the other.
            } finally {
                closeQuietly(from);
                closeQuietly(to);
            }
        });
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            // Nothing useful can be done with a socket that fails to close.
        }
    }
}
