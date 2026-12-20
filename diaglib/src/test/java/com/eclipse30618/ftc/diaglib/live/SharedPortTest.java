package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link SharedPort}'s sorting over in-memory connections ({@link FakeLink}: socket-like read timeouts, no
 * network). {@code SharedPortSocketTest} covers real sockets, the Limelight tunnel and the port.
 */
public final class SharedPortTest {
    private static final int T = 150;                                      // a short sort timeout for tests
    private static final byte[] HEARTBEAT = {6, 3, 2, 8};                  // AdvantageScope's RLOG_HEARTBEAT_DATA

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final Object owner = new Object();
    private final Taker tunnel = new Taker(), rlogSide = new Taker();
    private final List<SharedPort> ports = new ArrayList<>();
    private final List<FakeLink> links = new ArrayList<>();
    private RlogServer rlog;
    private HubThread hubs;
    private MatchLog log;

    @After public void tearDown() throws Exception {
        if (rlog != null) rlog.stop();
        for (SharedPort p : ports) {
            p.clearHttp(owner);
            p.clearRlog(rlogSide);
        }
        for (FakeLink l : links) l.close();
        if (log != null) log.close();
    }

    private SharedPort port(int timeoutMs, boolean http, boolean rlogOn) {
        SharedPort p = new SharedPort(0, timeoutMs);     // where sockets are blocked it just retries the bind
        ports.add(p);
        if (http) p.setHttp(owner, tunnel);
        if (rlogOn) p.setRlog(rlogSide);
        return p;
    }

    private FakeLink link() {
        FakeLink l = new FakeLink();
        links.add(l);
        return l;
    }

    /** A side that records what it is given. */
    static final class Taker implements SharedPort.Handler {
        final LinkedBlockingQueue<SharedPort.Link> taken = new LinkedBlockingQueue<>();

        @Override public void take(SharedPort.Link link) {
            taken.add(link);
        }

        SharedPort.Link next(long ms) throws InterruptedException {
            return taken.poll(ms, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * One connection in memory: the test sends chunks (each one arrives as one read, like a TCP segment), the
     * server side reads them with a socket-like timeout (SocketTimeoutException) and writes into {@link #written}.
     */
    static final class FakeLink implements SharedPort.Link {
        private static final byte[] EOF = new byte[0];
        private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
        private final ByteArrayOutputStream written = new ByteArrayOutputStream();
        volatile boolean closed;
        volatile int timeout;
        private byte[] cur;
        private int pos;

        private final InputStream in = new InputStream() {
            @Override public int read() throws IOException {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                while (cur == null || pos >= cur.length) {
                    if (closed) return -1;
                    byte[] next;
                    try {
                        next = timeout == 0 ? chunks.take() : chunks.poll(timeout, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException();
                    }
                    if (next == null) throw new SocketTimeoutException("Read timed out");
                    if (next == EOF) {
                        chunks.offer(EOF);
                        return -1;
                    }
                    cur = next;
                    pos = 0;
                }
                int k = Math.min(len, cur.length - pos);
                System.arraycopy(cur, pos, b, off, k);
                pos += k;
                return k;
            }
        };

        private final OutputStream out = new OutputStream() {
            @Override public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                if (closed) throw new IOException("closed");
                synchronized (written) {
                    written.write(b, off, len);
                }
            }
        };

        void send(byte[] b) { chunks.offer(b.clone()); }
        void send(String s) { send(s.getBytes(StandardCharsets.ISO_8859_1)); }
        /** The client half-closes: reads end after what was sent. */
        void end() { chunks.offer(EOF); }

        byte[] written() {
            synchronized (written) {
                return written.toByteArray();
            }
        }

        String writtenText() { return new String(written(), StandardCharsets.ISO_8859_1); }

        @Override public InputStream in() throws IOException {
            if (closed) throw new IOException("closed");
            return in;
        }

        @Override public OutputStream out() throws IOException {
            if (closed) throw new IOException("closed");
            return out;
        }

        @Override public void readTimeout(int ms) { timeout = ms; }

        @Override public void close() {
            closed = true;
            chunks.offer(EOF);
        }
    }

    /** Everything a side reads from a handed-over link until the client's end. */
    private static byte[] readAll(SharedPort.Link l) throws IOException {
        l.readTimeout(0);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        InputStream in = l.in();
        byte[] buf = new byte[3];                                          // small reads: head and rest in pieces
        int n;
        while ((n = in.read(buf)) >= 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.ISO_8859_1); }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static void waitFor(java.util.function.BooleanSupplier ok, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > until) throw new AssertionError("timed out: " + what);
            Thread.sleep(5);
        }
    }

    // ---- The rule --------------------------------------------------------------------------------------

    @Test public void theTimeoutFitsAdvantageScopesTimers() {
        assertTrue(SharedPort.SORT_TIMEOUT_MS > 500);                    // longer than its heartbeat interval
        assertTrue(SharedPort.SORT_TIMEOUT_MS + 1000 < 3000);             // far inside its 3 s data timeout
        assertEquals(SharedPort.PORT, RlogServer.DEFAULT_PORT);
        int longest = 0;
        for (String m : SharedPort.HTTP_METHODS) longest = Math.max(longest, m.length());
        assertEquals(longest, SharedPort.MAX_HEAD);
    }

    @Test public void classifyMatchesWholeMethodsAndASpaceOnly() {
        assertEquals(SharedPort.HTTP, SharedPort.classify(ascii("GET "), 4));
        assertEquals(SharedPort.HTTP, SharedPort.classify(ascii("OPTIONS "), 8));
        assertEquals(SharedPort.MORE, SharedPort.classify(ascii("GE"), 2));
        assertEquals(SharedPort.MORE, SharedPort.classify(ascii("GET"), 3));
        assertEquals(SharedPort.MORE, SharedPort.classify(ascii("P"), 1));      // POST, PUT, PATCH
        assertEquals(SharedPort.OTHER, SharedPort.classify(ascii("GETX"), 4));
        assertEquals(SharedPort.OTHER, SharedPort.classify(ascii("get "), 4));
        assertEquals(SharedPort.OTHER, SharedPort.classify(HEARTBEAT, 1));     // 0x06: at the first byte
        assertEquals(SharedPort.OTHER, SharedPort.classify(new byte[] {'G', 3}, 2));
        assertEquals(SharedPort.OTHER, SharedPort.classify(ascii("X"), 1));
        assertEquals(SharedPort.MORE, SharedPort.classify(new byte[0], 0));
    }

    @Test public void everyHttpMethodGoesToTheTunnelWithItsBytesIntact() throws Exception {
        SharedPort p = port(T, true, true);
        for (String m : SharedPort.HTTP_METHODS) {
            byte[] request = ascii(m + "/stream.mjpg HTTP/1.1\r\nHost: 192.168.43.1:5800\r\n\r\n");
            FakeLink l = link();
            long t0 = System.nanoTime();
            assertTrue(p.offer(l));
            l.send(request);
            l.end();
            SharedPort.Link got = tunnel.next(2000);
            assertNotNull(m, got);
            assertTrue(m + " sorted at once", (System.nanoTime() - t0) / 1_000_000 < T);
            assertArrayEquals(m, request, readAll(got));
        }
        assertNull(rlogSide.next(T * 2));
    }

    @Test public void aRequestSplitAcrossReadsStillGoesToTheTunnel() throws Exception {
        SharedPort p = port(1000, true, true);
        FakeLink l = link();
        p.offer(l);
        l.send("G");
        Thread.sleep(50);
        l.send("ET ");
        Thread.sleep(50);
        l.send("/ HTTP/1.1\r\n\r\n");
        l.end();
        SharedPort.Link got = tunnel.next(2000);
        assertNotNull(got);
        assertEquals("GET / HTTP/1.1\r\n\r\n", new String(readAll(got), StandardCharsets.ISO_8859_1));
        assertNull(rlogSide.next(50));
    }

    @Test public void theHeartbeatGoesToRlogAtOnceWithItsBytes() throws Exception {
        SharedPort p = port(1000, true, true);
        FakeLink l = link();
        long t0 = System.nanoTime();
        p.offer(l);
        l.send(HEARTBEAT);
        l.send(HEARTBEAT);
        l.end();
        SharedPort.Link got = rlogSide.next(2000);
        assertNotNull(got);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500);          // not by the 1 s timeout
        assertArrayEquals(concat(HEARTBEAT, HEARTBEAT), readAll(got));
        assertNull(tunnel.next(50));
    }

    @Test public void silenceGoesToRlogAfterTheTimeout() throws Exception {
        SharedPort p = port(T, true, true);
        FakeLink l = link();
        long t0 = System.nanoTime();
        p.offer(l);
        SharedPort.Link got = rlogSide.next(2000);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertNotNull(got);
        assertTrue(ms + " ms", ms >= T - 5);
        l.send(HEARTBEAT);                                                 // the stream goes on as RLOG's
        l.end();
        assertArrayEquals(HEARTBEAT, readAll(got));
        assertNull(tunnel.next(50));
    }

    /** "GE", then nothing: RLOG at the timeout (HTTP clients never pause mid-method), and the 2 bytes kept. */
    @Test public void aMethodPrefixThenSilenceGoesToRlogAtTheTimeoutWithItsBytes() throws Exception {
        SharedPort p = port(T, true, true);
        FakeLink l = link();
        long t0 = System.nanoTime();
        p.offer(l);
        l.send("GE");
        SharedPort.Link got = rlogSide.next(2000);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertNotNull(got);
        assertTrue(ms + " ms", ms >= T - 5);
        l.send("T / HTTP/1.1\r\n\r\n");
        l.end();
        assertEquals("GET / HTTP/1.1\r\n\r\n", new String(readAll(got), StandardCharsets.ISO_8859_1));
        assertNull(tunnel.next(50));
    }

    @Test public void notQuiteAMethodGoesToRlogAtOnce() throws Exception {
        SharedPort p = port(1000, true, true);
        byte[][] cases = {ascii("GETX"), {'G', 3, 2, 8}, ascii("get / HTTP/1.1\r\n\r\n"), ascii("GET\t/"),
                {(byte) 0x16, 3, 1, 0}};                                   // the last: a TLS ClientHello
        for (byte[] c : cases) {
            FakeLink l = link();
            long t0 = System.nanoTime();
            p.offer(l);
            l.send(c);
            l.end();
            SharedPort.Link got = rlogSide.next(2000);
            assertNotNull(new String(c, StandardCharsets.ISO_8859_1), got);
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 500);
            assertArrayEquals(c, readAll(got));
        }
        assertNull(tunnel.next(50));
    }

    // ---- A side not running ------------------------------------------------------------------------------

    @Test public void httpWhileTheTunnelIsOffGetsA503() throws Exception {
        SharedPort p = port(T, false, true);
        FakeLink l = link();
        p.offer(l);
        l.send("GET /stream.mjpg HTTP/1.1\r\nHost: x\r\n\r\n");
        waitFor(() -> l.closed, "closed");
        String text = l.writtenText();
        String body = SharedPort.INACTIVE + "\n";
        assertTrue(text, text.startsWith("HTTP/1.1 503 Service Unavailable\r\n"));
        assertTrue(text, text.contains("\r\nContent-Length: " + body.length() + "\r\n"));
        assertTrue(text, text.contains("\r\nConnection: close\r\n"));
        assertTrue(text, text.endsWith("\r\n\r\n" + body));
        assertEquals("Limelight tunnel not active: start a Diagnostics OpMode", SharedPort.INACTIVE);
        assertNull(rlogSide.next(50));

        FakeLink head = link();                                            // HEAD: no body
        p.offer(head);
        head.send("HEAD / HTTP/1.1\r\n\r\n");
        head.end();
        waitFor(() -> head.closed, "closed");
        assertTrue(head.writtenText(), head.writtenText().startsWith("HTTP/1.1 503"));
        assertTrue(head.writtenText(), head.writtenText().endsWith("\r\n\r\n"));
    }

    @Test public void rlogBytesWhileRlogIsOffAreClosed() throws Exception {
        SharedPort p = port(T, true, false);
        FakeLink beat = link(), quiet = link();
        p.offer(beat);
        beat.send(HEARTBEAT);
        p.offer(quiet);
        waitFor(() -> beat.closed && quiet.closed, "closed");
        assertEquals(0, beat.written().length);
        assertEquals(0, quiet.written().length);
        assertNull(tunnel.next(50));
    }

    @Test public void aClientGoneBeforeSayingAnythingIsClosed() throws Exception {
        SharedPort p = port(1000, true, true);
        FakeLink l = link();
        p.offer(l);
        l.send("GE");
        l.end();
        waitFor(() -> l.closed, "closed");
        assertNull(tunnel.next(50));
        assertNull(rlogSide.next(50));
    }

    // ---- Slow clients ----------------------------------------------------------------------------------

    @Test public void slowClientsDontHoldUpOthersAndTooManyAreClosed() throws Exception {
        SharedPort p = port(1000, true, true);
        List<FakeLink> silent = new ArrayList<>();
        for (int i = 0; i < SharedPort.MAX_SORTING - 1; i++) {
            FakeLink l = link();
            silent.add(l);
            assertTrue(p.offer(l));
        }
        FakeLink browser = link();
        long t0 = System.nanoTime();
        assertTrue(p.offer(browser));
        browser.send("GET / HTTP/1.1\r\n\r\n");
        assertNotNull(tunnel.next(2000));
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500);           // long before the silent ones' timeout
        FakeLink beat = link();
        assertTrue(p.offer(beat));
        beat.send(HEARTBEAT);
        assertNotNull(rlogSide.next(2000));                               // the heartbeat, not a silent one
        assertTrue(rlogSide.taken.isEmpty());

        FakeLink last = link();                                           // fills the cap again
        silent.add(last);
        assertTrue(p.offer(last));
        FakeLink extra = link();
        assertFalse(p.offer(extra));                                      // past the cap: closed at once
        assertTrue(extra.closed);

        for (int i = 0; i < silent.size(); i++) assertNotNull(rlogSide.next(3000));   // silence: RLOG
        FakeLink again = link();
        assertTrue(p.offer(again));                                       // room again
    }

    // ---- Ownership -------------------------------------------------------------------------------------

    @Test public void thePortIsOnWhileEitherSideIsSet() {
        SharedPort p = new SharedPort(0, T);
        ports.add(p);
        assertFalse(p.isOn());
        p.setHttp(owner, tunnel);
        assertTrue(p.isOn());
        p.setRlog(rlogSide);
        p.clearHttp(new Object());                                        // not the owner: no effect
        assertTrue(p.httpActive());
        p.clearHttp(owner);
        assertFalse(p.httpActive());
        assertTrue(p.isOn());                                             // RLOG still wants it
        p.clearRlog(rlogSide);
        assertFalse(p.isOn());
        assertEquals(-1, p.localPort());
        p.setRlog(rlogSide);                                              // and again
        assertTrue(p.isOn());
        p.clearRlog(rlogSide);
        assertFalse(p.isOn());
    }

    // ---- With the real RLOG server ----------------------------------------------------------------------

    @Test public void aSharedRlogServerStreamsToASortedConnection() throws Exception {
        SharedPort p = new SharedPort(0, T);
        ports.add(p);
        hubs = new HubThread(100);
        rlog = new RlogServer(p, hubs, RlogServer.QUEUE_FRAMES, RlogServer.HEARTBEAT_TIMEOUT_NS);
        assertTrue(rlog.isShared());
        assertEquals(0, rlog.port());
        rlog.start();
        assertTrue(p.rlogActive());
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42"));
        log.number("/Turret/AngleDeg", "deg").set(41.5);

        FakeLink l = link();
        p.offer(l);
        l.send(HEARTBEAT);
        waitFor(() -> rlog.clients() == 1, "the client");
        assertEquals(0, l.timeout);                                       // the sorter's timeout is gone
        RlogTestDecoder d = new RlogTestDecoder();
        waitFor(() -> {
            byte[] b = l.written();
            RlogTestDecoder fresh = new RlogTestDecoder();
            fresh.feed(b, b.length);
            return Double.valueOf(41.5).equals(fresh.lastValue("/Turret/AngleDeg"));
        }, "the log's values");
        byte[] b = l.written();
        d.feed(b, b.length);
        assertEquals(Integer.valueOf(2), d.revision);

        FakeLink browser = link();                                         // the tunnel is off: 503, RLOG unaffected
        p.offer(browser);
        browser.send("GET / HTTP/1.1\r\n\r\n");
        waitFor(() -> browser.closed, "closed");
        assertTrue(browser.writtenText().startsWith("HTTP/1.1 503"));
        assertEquals(1, rlog.clients());

        rlog.stop();
        assertFalse(p.rlogActive());
        assertFalse(p.isOn());
        waitFor(() -> l.closed, "closed by stop");
        rlog = null;
    }
}
