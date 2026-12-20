package com.eclipse30618.ftc.diaglib.live;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TCP 5800 on the Control Hub, shared by two servers that both need it: AdvantageScope's RLOG live source
 * ({@link RlogServer}; 5800 is AdvantageScope's default RLOG port, with no field in its Preferences to change it)
 * and the Limelight tunnel's 5800 (the camera's MJPEG stream; the Limelight web UI served through the tunnel on
 * 5801 builds its picture URL as {@code http://<page host>:5800}, and EclipseDashboard's preview uses it too).
 * One {@code ServerSocket} is bound here while either side wants it, and each connection is sorted by its first
 * bytes.
 *
 * <p><b>The rule.</b> A connection goes to the Limelight tunnel only if its first bytes are a complete HTTP
 * method token and a space: one of {@link #HTTP_METHODS} ({@code "GET "}, {@code "HEAD "}, ...). Browsers,
 * {@code requests}, OpenCV and FFmpeg send their request line as soon as they connect. Anything else goes to
 * RLOG: AdvantageScope's heartbeat {@code 06 03 02 08}, any other bytes, a prefix that stops matching
 * ({@code "GETX"}, {@code 'G'} then a non-letter), and silence until {@link #SORT_TIMEOUT_MS} (AdvantageScope
 * says nothing until its first heartbeat). Sorting stops at the first byte that rules out every method, so a
 * heartbeat is sorted at once; at most {@link #MAX_HEAD} bytes are read (the longest tokens, {@code "OPTIONS "}
 * and {@code "CONNECT "}). A prefix of a method followed by silence ({@code "GE"}, then nothing) goes to RLOG at
 * the timeout: a real HTTP client never pauses inside its method name, while RLOG ignores what it reads. Either
 * way the side that gets the connection reads every byte the sorter read, in order, before the rest of the
 * stream, so nothing is lost or reordered.
 *
 * <p>If a side is not running: an HTTP request gets a short {@code 503} text ({@link #INACTIVE}) and is closed;
 * anything else is closed (RLOG has no error message; AdvantageScope retries by itself).
 *
 * <p><b>The timeout, {@value #SORT_TIMEOUT_MS} ms.</b> AdvantageScope sends its heartbeat every 500 ms from a
 * global timer (not on connect), so its first bytes arrive within 500 ms of connecting plus Wi-Fi latency: 700 ms
 * normally sorts it by those bytes rather than by silence, and an HTTP client (request sent at once) has ample
 * time. It stays far inside AdvantageScope's limits (3 s to connect, which the kernel's accept already meets;
 * 3 s for the first data): RLOG then sends its first frame within one hub tick.
 *
 * <p>The accept thread never waits on a client: each connection is sorted on its own short-lived thread, at most
 * {@link #MAX_SORTING} at once (more are closed at once and reconnect). A busy port is retried every 2 s.
 *
 * <p>Fallback: if AdvantageScope ever changes what it sends first, {@code rlog.port} in
 * {@code FIRST/diaglib/settings.properties} moves RLOG to a port of its own (no sharing); 5800 then serves the
 * tunnel alone.
 */
public final class SharedPort {
    public static final int PORT = 5800;
    /** How long a connection may stay silent before it is given to RLOG; see the class comment. */
    static final int SORT_TIMEOUT_MS = 700;
    /** Connections being sorted at once; more are closed (each sort takes at most the timeout). */
    static final int MAX_SORTING = 16;
    static final String[] HTTP_METHODS = {
            "GET ", "HEAD ", "POST ", "PUT ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE "};
    static final int MAX_HEAD = 8;
    /** The 503's text while the Limelight tunnel isn't running. */
    static final String INACTIVE = "Limelight tunnel not active: start a Diagnostics OpMode";
    static final int DRAIN_MS = 300;
    private static final Charset ASCII = Charset.forName("US-ASCII");
    static final int MORE = 0, HTTP = 1, OTHER = 2;

    /** One accepted connection: a socket, or pipes in tests. */
    public interface Link extends Closeable {
        InputStream in() throws IOException;

        OutputStream out() throws IOException;

        /** Read timeout in ms (0: none), as {@link Socket#setSoTimeout}. */
        void readTimeout(int ms) throws IOException;
    }

    /** A side of the port. */
    public interface Handler {
        /**
         * Takes a sorted connection: {@code link.in()} first returns the bytes the sorter read, then the rest. Its
         * read timeout is the sorter's; set your own. Called on the sorter's thread: start a thread and return.
         * Throwing closes the link.
         */
        void take(Link link) throws IOException;
    }

    private static SharedPort instance;

    private final int port;
    private final int sortTimeoutMs;
    private final AtomicInteger sorting = new AtomicInteger();
    private final Object life = new Object();               // serialises setting/clearing a side (and its join)
    private volatile Handler http, rlog;
    private Object httpOwner;                                // under this
    private Run run;                                         // under this; null while unbound
    private Thread acceptThread;                             // under this
    private volatile ServerSocket server;
    private volatile int boundPort = -1;
    private volatile String problem;

    private static final class Run {
        volatile boolean on = true;
    }

    /** The app's, on TCP {@link #PORT}. */
    public static synchronized SharedPort get() {
        if (instance == null) instance = new SharedPort(PORT);
        return instance;
    }

    /** A sharer on {@code port} (0 = any free port, see {@link #localPort()}); the app's is {@link #get()}. */
    public SharedPort(int port) {
        this(port, SORT_TIMEOUT_MS);
    }

    SharedPort(int port, int sortTimeoutMs) {
        this.port = port;
        this.sortTimeoutMs = sortTimeoutMs;
    }

    public int port() { return port; }
    /** Whether the port is bound (false while unused or waiting for a busy port). */
    public boolean isListening() { return server != null; }
    /** The bound port, or -1. */
    public int localPort() { return server != null ? boundPort : -1; }
    /** Why it isn't listening, or null. */
    public String problem() { return problem; }
    synchronized boolean isOn() { return run != null; }
    boolean httpActive() { return http != null; }
    boolean rlogActive() { return rlog != null; }

    /** Routes HTTP connections to {@code h} (replacing another owner's); binds the port if needed. */
    public void setHttp(Object owner, Handler h) {
        synchronized (life) {
            synchronized (this) {
                httpOwner = owner;
                http = h;
            }
            update();
        }
    }

    /** Stops routing HTTP to {@code owner}'s handler (if it is still the one); unbinds if nothing is left. */
    public void clearHttp(Object owner) {
        synchronized (life) {
            synchronized (this) {
                if (httpOwner != owner) return;
                httpOwner = null;
                http = null;
            }
            update();
        }
    }

    void setRlog(Handler h) {
        synchronized (life) {
            rlog = h;
            update();
        }
    }

    void clearRlog(Handler h) {
        synchronized (life) {
            if (rlog != h) return;
            rlog = null;
            update();
        }
    }

    /** Binds while a side is set, unbinds when none is. Under {@link #life}. */
    private void update() {
        Thread stopping = null;
        ServerSocket s = null;
        synchronized (this) {
            boolean wanted = http != null || rlog != null;
            if (wanted && run == null) {
                final Run r = new Run();
                run = r;
                problem = null;
                acceptThread = new Thread(() -> acceptLoop(r), "DiagServer 5800 accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
            } else if (!wanted && run != null) {
                run.on = false;
                run = null;
                stopping = acceptThread;
                acceptThread = null;
                s = server;
                server = null;
                boundPort = -1;
                problem = null;
            }
        }
        if (stopping != null) {
            LiveServer.closeQuietly(s);
            stopping.interrupt();
            LiveServer.joinQuietly(stopping);
            LiveServer.log("TCP " + port + " (RLOG and Limelight) closed");
        }
    }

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
                if (!reported) LiveServer.log(problem);
                reported = true;
                if (!LiveServer.sleep(LiveServer.RETRY_MS)) break;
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
            LiveServer.log("TCP " + boundPort + " (RLOG and Limelight) listening");
            reported = false;
            try {
                while (r.on) {
                    Socket c = s.accept();
                    try {
                        c.setTcpNoDelay(true);
                    } catch (IOException | RuntimeException ignored) {
                        // sorted anyway
                    }
                    offer(link(c));
                }
            } catch (IOException | RuntimeException e) {
                if (r.on) {
                    problem = "accept failed: " + e;
                    LiveServer.log("TCP " + port + ": " + problem);
                }
            } finally {
                synchronized (this) {
                    if (server == s) {
                        server = null;
                        boundPort = -1;
                    }
                }
                LiveServer.closeQuietly(s);
            }
        }
    }

    /** Sorts {@code raw} on a thread of its own; past {@link #MAX_SORTING} at once it is closed. False if so. */
    boolean offer(final Link raw) {
        if (sorting.incrementAndGet() > MAX_SORTING) {
            sorting.decrementAndGet();
            LiveServer.closeQuietly(raw);
            return false;
        }
        try {
            Thread t = new Thread(() -> {
                try {
                    sort(raw);
                } finally {
                    sorting.decrementAndGet();
                }
            }, "DiagServer 5800 sort");
            t.setDaemon(true);
            t.start();
            return true;
        } catch (RuntimeException | Error e) {          // no thread: give up on this one
            sorting.decrementAndGet();
            LiveServer.closeQuietly(raw);
            return false;
        }
    }

    /** Reads the first bytes (see the class comment) and hands the connection over. */
    void sort(Link raw) {
        byte[] head = new byte[MAX_HEAD];
        int n = 0;
        int verdict = MORE;
        long deadline = System.nanoTime() + sortTimeoutMs * 1_000_000L;
        InputStream in;
        try {
            in = raw.in();
        } catch (IOException | RuntimeException e) {
            LiveServer.closeQuietly(raw);
            return;
        }
        try {
            while (verdict == MORE) {
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) break;
                raw.readTimeout((int) left);
                int r = in.read(head, n, MAX_HEAD - n);
                if (r < 0) {                                       // gone before saying who it is
                    LiveServer.closeQuietly(raw);
                    return;
                }
                n += r;
                verdict = classify(head, n);
            }
        } catch (SocketTimeoutException e) {
            // silence: RLOG
        } catch (IOException | RuntimeException e) {
            LiveServer.closeQuietly(raw);
            return;
        }
        if (verdict == HTTP) {
            Handler h = http;
            if (h == null) refuse(raw, head, n);
            else hand(h, new Sorted(raw, new Head(head, n, in)));
        } else {
            Handler h = rlog;
            if (h == null) LiveServer.closeQuietly(raw);
            else hand(h, new Sorted(raw, new Head(head, n, in)));
        }
    }

    /** {@link #HTTP} if {@code b[0..n)} starts with a method and a space, {@link #MORE} if it may yet. */
    static int classify(byte[] b, int n) {
        boolean prefix = false;
        for (String m : HTTP_METHODS) {
            int k = Math.min(n, m.length());
            boolean same = true;
            for (int i = 0; i < k && same; i++) same = b[i] == m.charAt(i);
            if (!same) continue;
            if (n >= m.length()) return HTTP;
            prefix = true;
        }
        return prefix ? MORE : OTHER;
    }

    private static void hand(Handler h, Link link) {
        try {
            h.take(link);
        } catch (IOException | RuntimeException e) {
            LiveServer.closeQuietly(link);
        }
    }

    /** The 503 while the tunnel isn't running; reads what the client sent so the close doesn't reset it. */
    private static void refuse(Link raw, byte[] head, int n) {
        try {
            byte[] body = (INACTIVE + "\n").getBytes(ASCII);
            boolean headOnly = n >= 5 && new String(head, 0, 5, ASCII).equals("HEAD ");
            String headers = "HTTP/1.1 503 Service Unavailable\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = raw.out();
            out.write(headers.getBytes(ASCII));
            if (!headOnly) out.write(body);
            out.flush();
            raw.readTimeout(DRAIN_MS);
            InputStream in = raw.in();
            byte[] buf = new byte[1024];
            int total = 0;
            while (total < 1 << 16) {
                int r = in.read(buf);
                if (r < 0) break;
                total += r;
            }
        } catch (IOException | RuntimeException ignored) {
            // closing anyway
        } finally {
            LiveServer.closeQuietly(raw);
        }
    }

    /** A socket as a {@link Link}. */
    public static Link link(final Socket s) {
        return new Link() {
            @Override public InputStream in() throws IOException { return s.getInputStream(); }
            @Override public OutputStream out() throws IOException { return s.getOutputStream(); }
            @Override public void readTimeout(int ms) throws IOException { s.setSoTimeout(ms); }
            @Override public void close() throws IOException { s.close(); }
        };
    }

    /** The connection as handed over: the bytes already read, then the rest of its input. */
    private static final class Sorted implements Link {
        private final Link raw;
        private final InputStream in;

        Sorted(Link raw, InputStream in) {
            this.raw = raw;
            this.in = in;
        }

        @Override public InputStream in() { return in; }
        @Override public OutputStream out() throws IOException { return raw.out(); }
        @Override public void readTimeout(int ms) throws IOException { raw.readTimeout(ms); }
        @Override public void close() throws IOException { raw.close(); }
    }

    /**
     * Returns {@code head} first, then {@code rest}. A read never mixes the two, so a timeout on {@code rest}
     * can't lose head bytes already copied (as {@link java.io.PushbackInputStream} could).
     */
    static final class Head extends InputStream {
        private final byte[] head;
        private final int end;
        private final InputStream rest;
        private int pos;

        Head(byte[] head, int n, InputStream rest) {
            this.head = head;
            this.end = n;
            this.rest = rest;
        }

        @Override public int read() throws IOException {
            if (pos < end) return head[pos++] & 0xff;
            return rest.read();
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (pos < end) {
                int k = Math.min(len, end - pos);
                System.arraycopy(head, pos, b, off, k);
                pos += k;
                return k;
            }
            return rest.read(b, off, len);
        }

        @Override public int available() throws IOException {
            return (end - pos) + rest.available();
        }

        @Override public void close() throws IOException {
            rest.close();
        }
    }
}
