package com.eclipse30618.ftc.diaglib;

import com.eclipse30618.ftc.diaglib.live.SharedPort;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * Simple TCP tunnel to forward Limelight traffic from the Control Hub to the network.
 *
 * This lets laptops connect to the Control Hub IP instead of the Limelight USB IP.
 * We forward raw TCP bytes, so it works for MJPEG, API, and websocket ports.
 *
 * A tunnel made with a {@link SharedPort} doesn't bind a port: it relays the HTTP connections the shared port
 * sorts out for it (5800, which AdvantageScope's RLOG uses too).
 */
public class LimelightTunnel implements AutoCloseable {
    // Where the Limelight actually lives (USB network).
    private final String remoteHost;
    private final int remotePort;
    // Where we listen on the Control Hub.
    private final String bindHost;
    private final int bindPort;
    // Non-null: connections come from this shared port instead of a port of our own.
    private final SharedPort shared;

    // When false, stop accepting clients and stop relays.
    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private Thread acceptThread;

    /**
     * Create a TCP tunnel from the bind host/port to the Limelight host/port.
     */
    public LimelightTunnel(String bindHost, int bindPort, String remoteHost, int remotePort) {
        this.bindHost = bindHost;
        this.bindPort = bindPort;
        this.remoteHost = remoteHost;
        this.remotePort = remotePort;
        this.shared = null;
    }

    /**
     * Create a tunnel to the Limelight host/port fed by {@code shared}'s HTTP connections (it binds nothing).
     */
    public LimelightTunnel(SharedPort shared, String remoteHost, int remotePort) {
        this.bindHost = null;
        this.bindPort = shared.port();
        this.remoteHost = remoteHost;
        this.remotePort = remotePort;
        this.shared = shared;
    }

    /** Start the tunnel accept loop in a background thread. */
    public void start() {
        if (running) {
            return;
        }
        running = true;
        if (shared != null) {
            shared.setHttp(this, this::take);
            return;
        }
        acceptThread = new Thread(this::runAcceptLoop, "LimelightTunnel");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @Override
    public void close() {
        // Stop listening and close the server socket.
        running = false;
        if (shared != null) {
            shared.clearHttp(this);
            return;
        }
        ServerSocket server = serverSocket;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** The port it listens on now, or -1 (tests; a shared tunnel's is the shared port's). */
    int localPort() {
        if (shared != null) {
            return shared.localPort();
        }
        ServerSocket server = serverSocket;
        return server == null || !server.isBound() ? -1 : server.getLocalPort();
    }

    private void runAcceptLoop() {
        /*
         * Accept incoming TCP clients and spawn a relay thread for each one.
         * Each connection gets a fresh socket to the Limelight device.
         */
        try (ServerSocket server = new ServerSocket()) {
            serverSocket = server;
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(bindHost, bindPort));
            while (running) {
                Socket client = server.accept();
                try {
                    client.setTcpNoDelay(true);
                } catch (IOException ignored) {
                }
                take(SharedPort.link(client));
            }
        } catch (IOException ignored) {
        } finally {
            running = false;
        }
    }

    /** One client (from our accept loop or the shared port): relayed on a thread of its own. */
    private void take(SharedPort.Link client) {
        if (!running) {
            closeQuietly(client);
            return;
        }
        Thread thread = new Thread(() -> handleClient(client), "LimelightTunnelClient");
        thread.setDaemon(true);
        thread.start();
    }

    private void handleClient(SharedPort.Link client) {
        /*
         * Connect to the Limelight and relay traffic in both directions.
         * The downstream thread is Limelight -> client, this thread is client -> Limelight.
         */
        // Each client gets its own remote Limelight connection.
        try (Socket remote = new Socket()) {
            remote.connect(new InetSocketAddress(remoteHost, remotePort), 1000);
            remote.setTcpNoDelay(true);
            client.readTimeout(2000);
            remote.setSoTimeout(2000);

            // Two-way relay: remote -> client and client -> remote.
            InputStream remoteIn = remote.getInputStream();
            OutputStream clientOut = client.out();
            Thread downstream = new Thread(() -> relay(remoteIn, clientOut), "LimelightTunnelDownstream");
            downstream.setDaemon(true);
            downstream.start();
            relay(client.in(), remote.getOutputStream());
        } catch (IOException ignored) {
        } finally {
            closeQuietly(client);
        }
    }

    private void relay(InputStream in, OutputStream out) {
        /*
         * Pump bytes until EOF or shutdown; timeouts allow periodic shutdown checks.
         */
        try {
            byte[] buffer = new byte[4096];
            while (running) {
                try {
                    int read = in.read(buffer);
                    if (read == -1) {
                        return;
                    }
                    out.write(buffer, 0, read);
                    out.flush();
                } catch (SocketTimeoutException ignored) {
                    if (!running) {
                        return;
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(SharedPort.Link link) {
        try {
            link.close();
        } catch (IOException ignored) {
        }
    }
}
