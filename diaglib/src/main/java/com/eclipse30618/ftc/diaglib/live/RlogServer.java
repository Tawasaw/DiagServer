package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AdvantageScope's live source "RLOG Server": the attached {@link MatchLog} as AdvantageKit's RLOG stream
 * (revision 2, see {@link RlogEncoder}), on TCP {@link #DEFAULT_PORT}, AdvantageScope's default RLOG port. It is
 * fed from the same {@link LiveHub} as the protocol-3 {@link LiveServer} and is switched on and off with it
 * ("Enable DiagServer"); it only sends, so tunables are changed over protocol 3.
 *
 * <p>On 5800 it shares the port with the Limelight tunnel through {@link SharedPort}, which gives it every
 * connection that doesn't start with an HTTP method (AdvantageScope's heartbeat, or silence). On any other port
 * ({@code rlog.port} in {@code settings.properties}) it binds the port alone.
 *
 * <p>The network framing is AdvantageKit's {@code RLOGServer}'s, which AdvantageScope's main process reads:
 * each frame is a 4-byte big-endian length and that many bytes; an empty frame is a keepalive. A client's
 * first frame is the revision, every key and every current value; then one frame of changes every 20 ms
 * (50 Hz). AdvantageScope sends a 4-byte heartbeat every 500 ms; a client silent for 3 s is disconnected
 * (AdvantageKit does the same), and AdvantageScope reconnects by itself.
 *
 * <p>One connection shows one log, from its start: a client that connects between OpModes waits (keepalives)
 * for the next log; after STOP it keeps the finished log (its last values, then keepalives) until the next
 * OpMode's log attaches, then the connection is closed so AdvantageScope reconnects and starts a fresh view
 * (its time starts again at 0 with the new file).
 *
 * <p>Slow clients never slow the robot: each has a queue of {@link #QUEUE_FRAMES} frames; while it is full
 * new frames are dropped (and counted), and once there is room the client gets the full current state again.
 * Nothing here throws into robot code; a busy port is retried every 2 s.
 */
public final class RlogServer {
    /** AdvantageKit's and AdvantageScope's 5800, shared with the Limelight tunnel's 5800 ({@link SharedPort}). */
    public static final int DEFAULT_PORT = SharedPort.PORT;
    public static final int RATE_HZ = 50;
    static final long CYCLE_NS = 1_000_000_000L / RATE_HZ;
    static final int MAX_CLIENTS = 8;
    static final int QUEUE_FRAMES = 128;
    static final long KEEPALIVE_NS = 100_000_000L;
    static final long HEARTBEAT_TIMEOUT_NS = 3_000_000_000L;
    static final long RETRY_MS = LiveServer.RETRY_MS;
    private static final byte[] KEEPALIVE = new byte[4];
    private static final byte[] FINISH = new byte[0];

    private final int port;
    private final SharedPort shared;                            // non-null: connections come sorted from it
    private final HubThread hubs;
    private final LiveHub hub;
    private final int queueFrames;
    private final long heartbeatTimeoutNs;
    private final CopyOnWriteArrayList<Connection> connections = new CopyOnWriteArrayList<>();
    private final AtomicLong dropped = new AtomicLong();
    private final Feed feed = new Feed();
    private volatile Run run;
    private volatile ServerSocket server;
    private volatile int boundPort = -1;
    private volatile String problem;
    private Thread acceptThread;

    private static final class Run {
        volatile boolean on = true;
    }

    private final HubThread.User user = new HubThread.User() {
        @Override public int clients() {
            return connections.size();
        }

        @Override public void afterTick(long now) {
            for (Connection c : connections) {
                if (now - c.lastHeard > heartbeatTimeoutNs) c.close();       // no heartbeat: the link is gone
                else if (c.finishing && now - c.finishedAt > heartbeatTimeoutNs) c.close();   // never read its last frames
            }
        }
    };

    /** A server fed from {@code hubs} on {@code port} (0 = any free port, see {@link #localPort()}); 5800 is shared. */
    RlogServer(int port, HubThread hubs) {
        this(port, hubs, QUEUE_FRAMES, HEARTBEAT_TIMEOUT_NS);
    }

    RlogServer(int port, HubThread hubs, int queueFrames, long heartbeatTimeoutNs) {
        this(port, port == SharedPort.PORT ? SharedPort.get() : null, hubs, queueFrames, heartbeatTimeoutNs);
    }

    /** A server taking its connections from {@code shared} (tests use a sharer of their own). */
    RlogServer(SharedPort shared, HubThread hubs, int queueFrames, long heartbeatTimeoutNs) {
        this(shared.port(), shared, hubs, queueFrames, heartbeatTimeoutNs);
    }

    private RlogServer(int port, SharedPort shared, HubThread hubs, int queueFrames, long heartbeatTimeoutNs) {
        this.port = port;
        this.shared = shared;
        this.hubs = hubs;
        this.hub = hubs.hub;
        this.queueFrames = queueFrames;
        this.heartbeatTimeoutNs = heartbeatTimeoutNs;
    }

    /** The app's RLOG server (in {@link LiveServers}); not started by this. */
    public static RlogServer get() {
        return LiveServers.get().rlog();
    }

    /** Starts listening; does nothing if already running. */
    public synchronized void start() {
        if (run != null) return;
        final Run r = new Run();
        run = r;
        problem = null;
        synchronized (hub.lock) {
            hub.addClient(feed);
            feed.described(hub.description());
        }
        hubs.join(user);
        if (shared != null) {
            shared.setRlog(take);
            LiveServer.log("RLOG server on, TCP " + port + " (shared with the Limelight tunnel)");
            return;
        }
        acceptThread = new Thread(() -> acceptLoop(r), "DiagServer RLOG accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        LiveServer.log("RLOG server on, TCP " + port);
    }

    /** {@link SharedPort}'s RLOG side: the bytes it read are heartbeats like any others. */
    private final SharedPort.Handler take = link -> {
        link.readTimeout(0);                                    // the sorter's timeout would end the reader
        connect(link.in(), link.out(), link);
    };

    /** Disconnects everyone and stops listening. */
    public void stop() {
        Thread a;
        synchronized (this) {
            Run r = run;
            if (r == null) return;
            r.on = false;
            run = null;
            a = acceptThread;
            acceptThread = null;
            boundPort = -1;
        }
        if (shared != null) shared.clearRlog(take);
        else closeServerSocket();
        for (Connection c : connections) c.close();
        connections.clear();
        hub.removeClient(feed);
        synchronized (hub.lock) {
            feed.encoder = null;
        }
        if (a != null) {
            a.interrupt();
            LiveServer.joinQuietly(a);
        }
        hubs.leave(user);
        LiveServer.log("RLOG server off");
    }

    public boolean isRunning() { return run != null; }
    /** Whether the port is bound (false while waiting for a busy port). */
    public boolean isListening() { return run != null && (shared != null ? shared.isListening() : server != null); }
    public int clients() { return connections.size(); }
    /** The bound port, or -1. */
    public int localPort() {
        if (run == null) return -1;
        return shared != null ? shared.localPort() : boundPort;
    }
    /** Whether it shares TCP 5800 with the Limelight tunnel ({@link SharedPort}). */
    public boolean isShared() { return shared != null; }
    /** The port it listens on (0: any free port). */
    public int port() { return port; }
    /** Frames not sent to slow clients, and events not kept, since it was created. */
    public long dropped() { return dropped.get(); }

    /** One line for telemetry: "off", "on: TCP 5800 (shared with Limelight), 1 client", or why it isn't listening. */
    public String status() {
        if (run == null) return "off";
        String p = shared != null ? shared.problem() : problem;
        StringBuilder b = new StringBuilder("on: ");
        if (!isListening()) b.append("not listening (").append(p == null ? "starting" : p).append(')');
        else b.append("TCP ").append(localPort()).append(shared != null ? " (shared with Limelight)" : "");
        b.append(", ").append(connections.size()).append(connections.size() == 1 ? " client" : " clients");
        long d = dropped.get();
        if (d > 0) b.append(", ").append(d).append(" frames dropped");
        return b.toString();
    }

    // ---- The hub's side (its thread, under hub.lock) ---------------------------------------------------

    private final class Feed implements LiveHub.Client {
        RlogEncoder encoder;                                    // the shown log's; null between OpModes
        long nextDue;
        boolean cycled;
        private byte[] resync;                                  // this cycle's full state, made when needed

        @Override public void described(LiveHub.Description d) {
            if (encoder != null && encoder.log() != d.log) {
                // The shown log closed or another replaced it: its clients get its last values first.
                if (showing(encoder.log())) {
                    byte[] last = cycle(System.nanoTime());
                    for (Connection c : connections) if (c.showing == encoder.log() && !c.finishing) deliver(c, last);
                }
                encoder = null;
            }
            if (encoder == null && d.log != null) {
                encoder = new RlogEncoder(d.log);
                cycled = false;
            }
        }

        @Override public void pushed(LiveHub.Description d, LiveHub.Push p) {
            if (p.kind != LiveHub.Push.Kind.EVENT || encoder == null || p.log != encoder.log()) return;
            if (connections.isEmpty()) return;
            long was = encoder.eventsDropped();
            encoder.event(p.micros, p.text);
            dropped.addAndGet(encoder.eventsDropped() - was);
        }

        @Override public void tick(LiveHub.Description d, long now) {
            if (connections.isEmpty()) {
                if (encoder != null) encoder.discardEvents();
                cycled = false;
                return;
            }
            MatchLog shown = encoder == null ? null : encoder.log();
            boolean newcomers = false;
            for (Connection c : connections) {
                if (c.finishing) continue;
                if (c.showing == null) newcomers |= shown != null;
                else if (shown != null && c.showing != shown) c.finish();       // a new log: start afresh
            }
            if (shown != null && (newcomers || !cycled || now - nextDue >= 0)) {
                byte[] frame = cycle(now);
                nextDue = !cycled || now - nextDue >= CYCLE_NS ? now + CYCLE_NS : nextDue + CYCLE_NS;
                cycled = true;
                byte[] first = null;
                for (Connection c : connections) {
                    if (c.finishing) continue;
                    if (c.showing == null) {
                        if (first == null) first = RlogEncoder.frame(encoder.newcomer());
                        c.showing = shown;
                        c.offer(first, true);
                    } else if (c.showing == shown) {
                        deliver(c, frame);
                    }
                }
            }
            for (Connection c : connections) c.keepAlive(now);
        }

        private byte[] cycle(long now) {
            resync = null;
            return RlogEncoder.frame(encoder.cycle(now));
        }

        /** This cycle's changes, or for a client that fell behind and has room again, the full state. */
        private void deliver(Connection c, byte[] frame) {
            if (c.behind && c.hasRoom()) {
                if (resync == null) resync = RlogEncoder.frame(encoder.resync());
                c.behind = false;
                c.offer(resync, true);
            } else {
                c.offer(frame, false);
            }
        }

        private boolean showing(MatchLog log) {
            for (Connection c : connections) if (c.showing == log && !c.finishing) return true;
            return false;
        }
    }

    // ---- Connections -------------------------------------------------------------------------------------

    private void acceptLoop(Run r) {
        boolean reported = false;
        while (r.on) {
            ServerSocket s = null;
            try {
                s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress("0.0.0.0", port));
            } catch (IOException | RuntimeException e) {
                LiveServer.closeQuietly(s);
                problem = "TCP " + port + " is in use or unavailable (" + e.getMessage() + "); retrying";
                if (!reported) LiveServer.log("RLOG server: " + problem);
                reported = true;
                if (!LiveServer.sleep(RETRY_MS)) break;
                continue;
            }
            synchronized (this) {
                if (!r.on) {
                    LiveServer.closeQuietly(s);
                    break;
                }
                server = s;
                boundPort = s.getLocalPort();
                problem = null;
            }
            if (reported) LiveServer.log("RLOG server listening on TCP " + boundPort);
            reported = false;
            try {
                while (r.on) accepted(s.accept());
            } catch (IOException | RuntimeException e) {
                if (r.on) {
                    problem = "accept failed: " + e;
                    LiveServer.log("RLOG server: " + problem);
                }
            } finally {
                closeServerSocket();
            }
        }
    }

    private void accepted(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            connect(socket.getInputStream(), socket.getOutputStream(), socket);
        } catch (IOException | RuntimeException e) {
            LiveServer.closeQuietly(socket);
        }
    }

    /**
     * Serves one client over any pair of streams (a socket's, or pipes in tests); {@code link} closes both.
     * Past {@link #MAX_CLIENTS} it closes at once (RLOG has no error message). False if refused.
     */
    boolean connect(InputStream in, OutputStream out, Closeable link) {
        if (run == null || connections.size() >= MAX_CLIENTS) {
            LiveServer.closeQuietly(link);
            return false;
        }
        Connection c = new Connection(in, out, link);
        connections.add(c);
        c.start();
        return true;
    }

    /** One client: a reader thread taking its heartbeats, a writer thread sending its frames. */
    private final class Connection {
        final InputStream input;
        final OutputStream output;
        final Closeable link;
        final LinkedBlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
        final AtomicInteger size = new AtomicInteger();
        volatile long lastHeard = System.nanoTime();
        private volatile boolean closed;
        // The hub's thread only:
        MatchLog showing;                                       // the log this connection shows; null: none yet
        boolean behind;                                         // frames were dropped: send the full state next
        volatile boolean finishing;                             // last frames queued, then it closes
        long finishedAt;
        long lastOffer = System.nanoTime();

        Connection(InputStream input, OutputStream output, Closeable link) {
            this.input = input;
            this.output = output;
            this.link = link;
        }

        void start() {
            Thread r = new Thread(this::readLoop, "DiagServer RLOG in");
            r.setDaemon(true);
            Thread w = new Thread(this::writeLoop, "DiagServer RLOG out");
            w.setDaemon(true);
            r.start();
            w.start();
        }

        boolean hasRoom() {
            return size.get() < queueFrames;
        }

        /** Queues a frame; a droppable one is dropped (and the client marked behind) when the queue is full. */
        void offer(byte[] frame, boolean always) {
            if (closed || finishing) return;
            if (!always && !hasRoom()) {
                behind = true;
                dropped.incrementAndGet();
                return;
            }
            lastOffer = System.nanoTime();
            size.incrementAndGet();
            frames.offer(frame);
        }

        void keepAlive(long now) {
            if (closed || finishing || size.get() > 0 || now - lastOffer < KEEPALIVE_NS) return;
            offer(KEEPALIVE, false);
        }

        /** Sends what is queued, then closes. */
        void finish() {
            if (finishing) return;
            finishedAt = System.nanoTime();
            finishing = true;
            frames.offer(FINISH);
        }

        private void readLoop() {
            byte[] buf = new byte[256];
            try {
                while (!closed) {
                    int n = input.read(buf);
                    if (n < 0) break;
                    lastHeard = System.nanoTime();                     // any bytes are a heartbeat
                }
            } catch (IOException | RuntimeException ignored) {
                // disconnected
            } finally {
                close();
            }
        }

        private void writeLoop() {
            try (OutputStream out = new BufferedOutputStream(output, 1 << 14)) {
                while (!closed) {
                    byte[] f = frames.poll(100, TimeUnit.MILLISECONDS);
                    if (f == null) continue;
                    if (f == FINISH) break;
                    size.decrementAndGet();
                    out.write(f);
                    if (frames.isEmpty()) out.flush();
                }
                out.flush();
            } catch (IOException | InterruptedException | RuntimeException ignored) {
                // disconnected
            } finally {
                close();
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            connections.remove(this);
            frames.offer(FINISH);                                      // wakes the writer
            LiveServer.closeQuietly(link);
        }
    }

    private void closeServerSocket() {
        ServerSocket s;
        synchronized (this) {
            s = server;
            server = null;
        }
        LiveServer.closeQuietly(s);
    }
}
