package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The RLOG server's real threads (the shared hub's, per-client reader and writer) over in-memory pipes instead
 * of sockets, read with {@link RlogTestDecoder}. {@code RlogServerSocketTest} covers the sockets.
 */
public final class RlogStreamTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private HubThread hubs;
    private RlogServer server;
    private LiveServers app;
    private final List<MatchLog> logs = new ArrayList<>();
    private final List<Client> clients = new ArrayList<>();

    private void start(int queueFrames, long heartbeatTimeoutNs) {
        hubs = new HubThread(100);
        server = new RlogServer(0, hubs, queueFrames, heartbeatTimeoutNs);   // where sockets are blocked it retries the bind
        server.start();
    }

    @After public void tearDown() throws Exception {
        for (Client c : clients) c.close();
        if (server != null) server.stop();
        if (app != null) app.stop();
        for (MatchLog l : logs) l.close();
    }

    private MatchLog open(String opMode) {
        MatchLog l = MatchLog.open(tmp.getRoot(), opMode, RunInfo.of("BLUE2", "b42"));
        logs.add(l);
        return l;
    }

    /** AdvantageScope over two pipes: a heartbeat every 100 ms, and a reader feeding the decoder. */
    private final class Client implements AutoCloseable {
        final PipedOutputStream toServer = new PipedOutputStream();
        final PipedInputStream serverIn;
        final PipedOutputStream serverOut = new PipedOutputStream();
        final PipedInputStream fromServer;
        final RlogTestDecoder decoder = new RlogTestDecoder();
        final boolean accepted;
        volatile boolean beating, ended, reading;
        volatile Throwable failure;
        private final Thread heart, reader;

        Client(RlogServer to, boolean heartbeats, boolean read, int pipeBytes) throws IOException {
            serverIn = new PipedInputStream(toServer, 1024);
            fromServer = new PipedInputStream(serverOut, pipeBytes);
            accepted = to.connect(serverIn, serverOut, () -> {
                serverIn.close();
                serverOut.close();
            });
            beating = heartbeats;
            reading = read;
            heart = new Thread(() -> {
                try {
                    while (!ended) {
                        if (beating) {
                            toServer.write(new byte[] {6, 3, 2, 8});             // AdvantageScope's RLOG_HEARTBEAT_DATA
                            toServer.flush();
                        }
                        Thread.sleep(100);
                    }
                } catch (IOException | InterruptedException e) {
                    // the server hung up
                }
            });
            heart.setDaemon(true);
            reader = new Thread(() -> {
                byte[] buf = new byte[4096];
                try {
                    while (true) {
                        if (!reading) {
                            Thread.sleep(5);
                            continue;
                        }
                        int n = fromServer.read(buf);
                        if (n < 0) break;
                        synchronized (decoder) {
                            decoder.feed(buf, n);
                        }
                    }
                } catch (IOException | InterruptedException e) {
                    // the server's end is gone
                } catch (Throwable t) {
                    failure = t;
                } finally {
                    ended = true;
                }
            });
            reader.setDaemon(true);
            heart.start();
            reader.start();
            clients.add(this);
        }

        Client(boolean heartbeats, boolean read, int pipeBytes) throws IOException {
            this(server, heartbeats, read, pipeBytes);
        }

        Client() throws IOException {
            this(true, true, 1 << 16);
        }

        /** Waits until the decoder satisfies {@code ok}; fails with the decoder's error, if any. */
        void until(String what, java.util.function.Predicate<RlogTestDecoder> ok) throws InterruptedException {
            waitFor(() -> {
                if (failure != null) throw new AssertionError("decode failed", failure);
                synchronized (decoder) {
                    return ok.test(decoder);
                }
            }, what);
        }

        Object last(String key) {
            synchronized (decoder) {
                return decoder.lastValue(key);
            }
        }

        @Override public void close() throws IOException {
            ended = true;
            toServer.close();
        }
    }

    private static void waitFor(BooleanSupplier ok, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > until) throw new AssertionError("timed out: " + what);
            Thread.sleep(5);
        }
    }

    @Test public void aClientGetsTheLogItsChangesAndItsEndThenANewLogStartsAfresh() throws Exception {
        start(RlogServer.QUEUE_FRAMES, RlogServer.HEARTBEAT_TIMEOUT_NS);
        MatchLog log = open("Qual2 TeleOp");
        MatchLog.Number angle = log.number("/Turret/AngleDeg", "deg");
        MatchLog.Pose pose = log.pose("/Odometry/Robot");
        angle.set(41.5);
        pose.set(1, 2, 0.5);
        Client c = new Client();
        assertTrue(c.accepted);
        c.until("the newcomer data", d -> Double.valueOf(41.5).equals(d.lastValue("/Turret/AngleDeg")));
        synchronized (c.decoder) {
            assertEquals(Integer.valueOf(2), c.decoder.revision);
            assertEquals("Qual2 TeleOp", c.decoder.lastValue("/Metadata/opMode"));
            assertEquals(5L, c.decoder.lastValue(MatchLog.ALLIANCE_STATION));
            assertEquals("Pose2d", c.decoder.typesByKey.get("/Odometry/Robot").substring(7));
            assertEquals(3, c.decoder.schemas.size());
            assertEquals(2.0, RlogTestDecoder.pose(c.decoder.lastValue("/Odometry/Robot"))[1], 0);
        }

        angle.set(50);
        log.phase("RUN");
        log.event("Support", "hello");
        c.until("a change", d -> Double.valueOf(50).equals(d.lastValue("/Turret/AngleDeg")));
        c.until("an event", d -> "Support: hello".equals(d.lastValue(MatchLog.EVENTS)));
        c.until("enabled", d -> Boolean.TRUE.equals(d.lastValue(MatchLog.ENABLED)));
        synchronized (c.decoder) {
            double now = log.micros(System.nanoTime()) / 1e6;
            List<Double> cycles = c.decoder.cycles;
            double last = cycles.get(cycles.size() - 1);
            assertTrue(last + " vs " + now, last <= now && last > now - 1);   // the log's clock
            int sampled = 0;
            for (int i = 1; i < cycles.size(); i++) if (cycles.get(i) > cycles.get(i - 1)) sampled++;
            assertTrue(sampled > 0);
        }

        log.close();                                                     // STOP: the last values, then keepalives
        c.until("STOP", d -> "STOP".equals(d.lastValue(MatchLog.PHASE)) && Boolean.FALSE.equals(d.lastValue(MatchLog.ENABLED)));
        c.until("the STOP event", d -> String.valueOf(d.lastValue(MatchLog.EVENTS)).startsWith("STOP"));
        int frames, empty;
        synchronized (c.decoder) {
            frames = c.decoder.frames;
            empty = c.decoder.emptyFrames;
        }
        Thread.sleep(400);
        assertFalse(c.ended);                                             // the finished log stays on screen
        synchronized (c.decoder) {
            assertEquals(frames, c.decoder.frames);
            assertTrue(c.decoder.emptyFrames > empty);
        }

        MatchLog next = open("Park Auto 1");                              // the next OpMode: hang up, start afresh
        next.event("Auto", "go");                                         // (the hub describes a log that speaks at once)
        waitFor(() -> c.ended, "the first client is hung up");
        assertNull(c.failure);
        Client again = new Client();
        again.until("the next log", d -> "Park Auto 1".equals(d.lastValue("/Metadata/opMode")));
        synchronized (again.decoder) {
            assertEquals(Integer.valueOf(2), again.decoder.revision);
            assertNull(again.decoder.lastValue("/Turret/AngleDeg"));
            assertTrue(again.decoder.cycles.get(0) < 5);                  // the new log's clock starts at 0
        }
    }

    @Test public void aClientConnectedBetweenOpModesWaitsForTheNextLog() throws Exception {
        start(RlogServer.QUEUE_FRAMES, RlogServer.HEARTBEAT_TIMEOUT_NS);
        Client c = new Client();
        c.until("keepalives", d -> d.emptyFrames >= 2);
        synchronized (c.decoder) {
            assertNull(c.decoder.revision);
            assertEquals(0, c.decoder.frames);
        }
        MatchLog log = open("Qual2 TeleOp");
        log.flag("/Shot/Ready").set(true);
        log.event("Support", "hi");
        c.until("the log", d -> Boolean.TRUE.equals(d.lastValue("/Shot/Ready")));
        synchronized (c.decoder) {
            assertEquals(Integer.valueOf(2), c.decoder.revision);
        }
        assertTrue(server.status(), server.status().contains("1 client"));
    }

    @Test public void aClientWithoutHeartbeatsIsDisconnected() throws Exception {
        start(RlogServer.QUEUE_FRAMES, 300_000_000L);
        Client silent = new Client(false, true, 1 << 16);
        Client beating = new Client();
        waitFor(() -> silent.ended, "the silent client is dropped");
        Thread.sleep(500);
        assertFalse(beating.ended);
        assertEquals(1, server.clients());
    }

    @Test public void aSlowClientLosesFramesNotTheRobotAndCatchesUpWithTheFullState() throws Exception {
        start(4, 60_000_000_000L);
        MatchLog log = open("T");
        MatchLog.Text text = log.text("/Big/Text");
        MatchLog.Int count = log.integer("/Big/Count", "");
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < 3000; i++) pad.append('x');
        text.set(pad + "0");
        count.set(0);
        Client fast = new Client();
        Client slow = new Client(true, false, 1024);                       // reads nothing yet
        fast.until("started", d -> Long.valueOf(0).equals(d.lastValue("/Big/Count")));
        long i = 0;
        long until = System.currentTimeMillis() + 5000;
        while (server.dropped() == 0) {                                   // the robot loop never waits
            i++;
            text.set(pad + Long.toString(i));
            count.set(i);
            Thread.sleep(2);
            if (System.currentTimeMillis() > until) throw new AssertionError("nothing dropped: " + server.status());
        }
        assertTrue(server.status(), server.status().contains("frames dropped"));
        slow.reading = true;
        final long last = i + 1;
        count.set(last);
        text.set("done");
        slow.until("caught up", d -> Long.valueOf(last).equals(d.lastValue("/Big/Count")) && "done".equals(d.lastValue("/Big/Text")));
        fast.until("fast too", d -> Long.valueOf(last).equals(d.lastValue("/Big/Count")));
        assertNull(slow.failure);
        assertNull(fast.failure);
        assertEquals(2, server.clients());
    }

    @Test public void theNinthClientIsRefused() throws Exception {
        start(RlogServer.QUEUE_FRAMES, RlogServer.HEARTBEAT_TIMEOUT_NS);
        for (int i = 0; i < RlogServer.MAX_CLIENTS; i++) assertTrue(new Client().accepted);
        Client extra = new Client();
        assertFalse(extra.accepted);
        waitFor(() -> extra.ended, "the ninth is closed");
        assertEquals(RlogServer.MAX_CLIENTS, server.clients());
        clients.get(0).close();
        waitFor(() -> server.clients() == RlogServer.MAX_CLIENTS - 1, "a client leaves");
        assertTrue(new Client().accepted);
    }

    @Test public void stopDisconnectsEveryone() throws Exception {
        start(RlogServer.QUEUE_FRAMES, RlogServer.HEARTBEAT_TIMEOUT_NS);
        Client c = new Client();
        c.until("keepalives", d -> d.emptyFrames >= 1);
        assertTrue(server.status(), server.status().startsWith("on"));
        server.stop();
        waitFor(() -> c.ended, "hung up");
        assertEquals("off", server.status());
        assertFalse(hubs.isRunning());
        assertFalse(server.connect(new PipedInputStream(), new PipedOutputStream(), () -> {}));
    }

    // ---- One hub for both servers ------------------------------------------------------------------------

    /** A protocol-3 client over pipes (lines). */
    private static final class LineClient implements AutoCloseable {
        final PipedOutputStream toServer = new PipedOutputStream();
        final PipedInputStream fromServer;

        LineClient(LiveServer s) throws IOException {
            PipedInputStream serverIn = new PipedInputStream(toServer, 1 << 16);
            PipedOutputStream serverOut = new PipedOutputStream();
            fromServer = new PipedInputStream(serverOut, 1 << 16);
            assertTrue(s.connect(serverIn, serverOut, () -> {
                serverIn.close();
                serverOut.close();
            }));
        }

        void say(String line) throws IOException {
            toServer.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            toServer.flush();
        }

        String next(String prefix) throws IOException {
            while (true) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                int c;
                while ((c = fromServer.read()) != '\n') {
                    if (c < 0) return null;
                    b.write(c);
                }
                String l = b.toString("UTF-8");
                if (l.startsWith(prefix)) return l;
            }
        }

        @Override public void close() throws IOException {
            toServer.close();
        }
    }

    @Test public void bothServersShowTheSameLogFromOneHub() throws Exception {
        app = new LiveServers(0, 0, tmp.getRoot(), 100);
        app.start();
        MatchLog log = open("Qual2 TeleOp");
        final double[] p = {0.01};
        log.tunable("/Shooter/P", "", 0, 1, () -> p[0], v -> p[0] = v);
        waitFor(() -> app.hub().description().log == log, "described");

        Client c = new Client(app.rlog(), true, true, 1 << 16);
        try (LineClient v3 = new LineClient(app.live())) {
            c.until("the tunable", d -> Double.valueOf(0.01).equals(d.lastValue("/Shooter/P")));
            v3.say("SET /Shooter/P=0.5");
            assertEquals("OK", v3.next("OK"));
            c.until("the change, over RLOG", d -> Double.valueOf(0.5).equals(d.lastValue("/Shooter/P")));
            c.until("the Tune event", d -> String.valueOf(d.lastValue(MatchLog.EVENTS)).startsWith("Tune: /Shooter/P = 0.5"));
        }
    }
}
