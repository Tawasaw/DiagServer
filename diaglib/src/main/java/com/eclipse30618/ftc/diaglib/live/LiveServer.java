package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The live server, protocol version 3 ({@code docs/protocol.md}), TCP 5599. One per app: it runs while it is
 * enabled ("Enable DiagServer" / "Disable DiagServer" OpModes, remembered, default off), and each OpMode's
 * {@link MatchLog} attaches to it from open to close. While it runs, attached logs accept tunable changes;
 * while it is off there is no listener and tunables are read-only. The match log is written either way.
 *
 * <p>Nothing here throws into robot code. If the port is in use (a protocol-2 {@code DiagServer} holds it)
 * the server logs it, says so in {@link #status()} and tries again every 2 s.
 */
public final class LiveServer {
    public static final int PORT = 5599;
    public static final int MAX_RATE_HZ = 100;
    static final int MAX_CLIENTS = 8;
    static final int QUEUE_LINES = 1024;
    static final int MAX_LINE_BYTES = 4096;
    static final long TICK_MS = 5, IDLE_TICK_MS = 50, RETRY_MS = 2000;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String TAG = "DiagServer";

    private static LiveServer instance;
    private static LiveSettings settings = new LiveSettings(LiveSettings.defaultFile());

    private final int port;
    private final LiveHub hub;
    private final LogFiles logs;
    private final CopyOnWriteArrayList<Connection> connections = new CopyOnWriteArrayList<>();
    private volatile Run run;                             // null while stopped
    private volatile ServerSocket server;
    private volatile int boundPort = -1;
    private volatile String problem;
    private Thread acceptThread, hubThread;

    /** One start-to-stop span; threads from an earlier span see theirs switched off and end. */
    private static final class Run {
        volatile boolean on = true;
    }

    // ---- The app's server ------------------------------------------------------------------------------

    /** The app's server (port 5599, logs from {@link MatchLog#defaultFolder()}); not started by this. */
    public static synchronized LiveServer get() {
        if (instance == null) instance = new LiveServer(PORT, MatchLog.defaultFolder(), MAX_RATE_HZ);
        return instance;
    }

    /** Whether the server is switched on (saved in {@code FIRST/diaglib/settings.properties}; default off). */
    public static boolean enabled() {
        return settings().enabled();
    }

    /** Switches the server on or off, saves the choice for the next app start, and starts or stops it. */
    public static void setEnabled(boolean on) {
        try {
            if (!settings().setEnabled(on)) log("could not save the setting in " + settings().file());
            if (on) get().start();
            else get().stop();
        } catch (Throwable e) {
            log("could not switch the live server " + (on ? "on" : "off") + ": " + e);
        }
    }

    /** Starts the app's server if it is switched on (called at app start by {@link DiagServerOpModes}). */
    public static void startIfEnabled() {
        try {
            if (enabled()) get().start();
        } catch (Throwable e) {
            log("could not start the live server: " + e);
        }
    }

    static synchronized LiveSettings settings() { return settings; }
    static synchronized void useSettings(LiveSettings s) { settings = s; }   // tests
    static synchronized void useInstance(LiveServer s) { instance = s; }     // tests

    // ---- One server --------------------------------------------------------------------------------------

    /** A server on {@code port} (0 = any free port, see {@link #localPort()}) serving the logs in {@code logFolder}. */
    LiveServer(int port, File logFolder, int maxRateHz) {
        this.port = port;
        this.hub = new LiveHub(maxRateHz);
        this.logs = new LogFiles(logFolder);
    }

    /** Starts listening and attaches the open log, if any. Does nothing if already running. */
    public synchronized void start() {
        if (run != null) return;
        final Run r = new Run();
        run = r;
        problem = null;
        hub.start(true);
        acceptThread = new Thread(() -> acceptLoop(r), "DiagServer accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        hubThread = new Thread(() -> hubLoop(r), "DiagServer live");
        hubThread.setDaemon(true);
        hubThread.setPriority(Thread.MIN_PRIORITY);
        hubThread.start();
        log("live server on, TCP " + port);
    }

    /** Disconnects everyone, stops listening and makes the attached log's tunables read-only. */
    public void stop() {
        Thread a, h;
        synchronized (this) {
            Run r = run;
            if (r == null) return;
            r.on = false;
            run = null;
            hub.stop();
            a = acceptThread;
            h = hubThread;
            acceptThread = hubThread = null;
            boundPort = -1;
        }
        closeServerSocket();
        for (Connection c : connections) c.close();
        connections.clear();
        a.interrupt();
        h.interrupt();
        joinQuietly(a);
        joinQuietly(h);
        log("live server off");
    }

    public boolean isRunning() { return run != null; }
    /** Whether the port is bound (false while waiting for a busy port). */
    public boolean isListening() { return run != null && server != null; }
    public int clients() { return connections.size(); }
    /** The bound port, or -1. */
    public int localPort() { return boundPort; }
    public LiveHub hub() { return hub; }

    /** One line for telemetry: "off", "on: TCP 5599, 2 clients", or why it isn't listening. */
    public String status() {
        if (run == null) return "off";
        String p = problem;
        StringBuilder b = new StringBuilder("on: ");
        if (server == null) b.append("not listening (").append(p == null ? "starting" : p).append(')');
        else b.append("TCP ").append(boundPort);
        b.append(", ").append(connections.size()).append(connections.size() == 1 ? " client" : " clients");
        long dropped = hub.pushesDropped();
        for (Connection c : connections) dropped += c.queue.dropped();
        if (dropped > 0) b.append(", ").append(dropped).append(" lines dropped");
        MatchLog log = hub.attachedLog();
        if (log != null) b.append(", showing ").append(log.opModeName());
        return b.toString();
    }

    // ---- Threads -----------------------------------------------------------------------------------------

    private void acceptLoop(Run r) {
        boolean reported = false;
        while (r.on) {
            ServerSocket s = null;
            try {
                s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress("0.0.0.0", port));
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                problem = "TCP " + port + " is in use or unavailable (" + e.getMessage() + "); retrying";
                if (!reported) log(problem);
                reported = true;
                if (!sleep(RETRY_MS)) break;
                continue;
            }
            synchronized (this) {
                if (!r.on) {
                    closeQuietly(s);
                    break;
                }
                server = s;
                boundPort = s.getLocalPort();
                problem = null;
            }
            if (reported) log("live server listening on TCP " + boundPort);
            reported = false;
            try {
                while (r.on) accepted(s.accept());
            } catch (IOException | RuntimeException e) {
                if (r.on) {
                    problem = "accept failed: " + e;
                    log(problem);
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
            closeQuietly(socket);
        }
    }

    /**
     * Serves one client over any pair of streams (a socket's, or pipes in tests); {@code link} closes both.
     * Past {@link #MAX_CLIENTS} it answers {@code ERR busy too many clients} and closes. False if refused.
     */
    boolean connect(InputStream in, OutputStream out, java.io.Closeable link) throws IOException {
        if (connections.size() >= MAX_CLIENTS) {
            out.write("ERR busy too many clients\n".getBytes(UTF8));
            out.flush();
            closeQuietly(link);
            return false;
        }
        Connection c = new Connection(in, out, link);
        connections.add(c);
        hub.addClient(c.session);
        c.start();
        return true;
    }

    private void hubLoop(Run r) {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        } catch (Throwable ignored) {
            // host JVM
        }
        while (r.on) {
            try {
                hub.tick(System.nanoTime());
            } catch (RuntimeException e) {
                log("live server tick failed: " + e);
            }
            for (Connection c : connections) if (c.queue.overflowed()) c.close();
            if (!sleep(connections.isEmpty() ? IDLE_TICK_MS : TICK_MS)) break;     // no clients: wake rarely
        }
    }

    /** One client: a reader thread feeding its {@link Session}, a writer thread emptying its {@link OutQueue}. */
    private final class Connection {
        final InputStream input;
        final OutputStream output;
        final java.io.Closeable link;
        final OutQueue queue = new OutQueue(QUEUE_LINES);
        final Session session;
        private volatile boolean closed;

        Connection(InputStream input, OutputStream output, java.io.Closeable link) {
            this.input = input;
            this.output = output;
            this.link = link;
            this.session = new Session(hub, logs, queue);
        }

        void start() {
            Thread r = new Thread(this::readLoop, "DiagServer client in");
            r.setDaemon(true);
            Thread w = new Thread(this::writeLoop, "DiagServer client out");
            w.setDaemon(true);
            r.start();
            w.start();
        }

        private void readLoop() {
            try (InputStream in = new BufferedInputStream(input)) {
                LineReader lines = new LineReader(in, MAX_LINE_BYTES);
                while (!closed) {
                    String line = lines.next();
                    if (line == null) break;
                    if (line == LineReader.TOO_LONG) session.tooLong();
                    else session.receive(line);
                }
            } catch (IOException | RuntimeException ignored) {
                // disconnected
            } finally {
                close();
            }
        }

        private void writeLoop() {
            try (OutputStream out = new BufferedOutputStream(output, 1 << 14)) {
                byte[] buf = new byte[1 << 14];
                while (!closed) {
                    Object item = queue.take(100);
                    if (item == null) continue;
                    if (item == OutQueue.CLOSE) break;
                    if (item instanceof String) {
                        out.write(((String) item).getBytes(UTF8));
                        out.write('\n');
                    } else {
                        OutQueue.FileSend f = (OutQueue.FileSend) item;
                        if (!copy(f.file, f.size, out, buf)) break;   // can't keep the byte count: hang up
                    }
                    if (queue.size() == 0) out.flush();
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
            hub.removeClient(session);
            connections.remove(this);
            queue.close();
            closeQuietly(link);
        }
    }

    /** Copies exactly {@code size} bytes of {@code f}; false if the file ends sooner or can't be read. */
    static boolean copy(File f, long size, OutputStream out, byte[] buf) throws IOException {
        long left = size;
        try (InputStream in = new FileInputStream(f)) {
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) return false;
                out.write(buf, 0, n);
                left -= n;
            }
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    /** Lines of at most {@code max} bytes, UTF-8, LF-terminated (a trailing CR is dropped). */
    static final class LineReader {
        static final String TOO_LONG = new String("\u0000too long");

        private final InputStream in;
        private final int max;
        private final byte[] buf;

        LineReader(InputStream in, int max) {
            this.in = in;
            this.max = max;
            this.buf = new byte[max + 1];
        }

        /** The next line, {@link #TOO_LONG} for a discarded long line, or null at the end. */
        String next() throws IOException {
            int n = 0;
            boolean tooLong = false;
            while (true) {
                int b = in.read();
                if (b < 0) {
                    if (n == 0 && !tooLong) return null;
                    break;                                  // the last line had no LF
                }
                if (b == '\n') break;
                if (tooLong) continue;
                if (n == max + 1) {                          // max bytes plus a possible CR before the LF
                    tooLong = true;
                    continue;
                }
                buf[n++] = (byte) b;
            }
            if (n > 0 && buf[n - 1] == '\r') n--;
            if (tooLong || n > max) return TOO_LONG;
            return new String(buf, 0, n, UTF8);
        }
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private void closeServerSocket() {
        ServerSocket s;
        synchronized (this) {
            s = server;
            server = null;
        }
        closeQuietly(s);
    }

    private static boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    private static volatile boolean robotLogWorks = true;

    static void log(String text) {
        if (!robotLogWorks) return;
        try {
            com.qualcomm.robotcore.util.RobotLog.ii(TAG, text);
        } catch (Throwable e) {
            robotLogWorks = false;                           // host unit tests
        }
    }
}
