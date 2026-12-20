package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The RLOG server over real sockets on 127.0.0.1 (any free port), the way AdvantageScope connects. Needs a
 * network stack that allows local sockets: skip it where sockets are blocked (SKIP=...SocketTest).
 */
public final class RlogServerSocketTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private HubThread hubs;
    private RlogServer server;
    private MatchLog log;

    @Before public void setUp() throws Exception {
        hubs = new HubThread(100);
        server = new RlogServer(0, hubs);
        server.start();
        long until = System.currentTimeMillis() + 3000;
        while (!server.isListening() && System.currentTimeMillis() < until) Thread.sleep(10);
        assertTrue(server.status(), server.isListening());
    }

    @After public void tearDown() {
        server.stop();
        if (log != null) log.close();
    }

    /** Reads frames into a decoder; sends AdvantageScope's heartbeat between reads. */
    private final class Client implements AutoCloseable {
        final Socket socket;
        final InputStream in;
        final RlogTestDecoder decoder = new RlogTestDecoder();
        private long lastBeat;

        Client() throws IOException {
            socket = new Socket("127.0.0.1", server.localPort());
            socket.setSoTimeout(100);
            in = socket.getInputStream();
        }

        /** Reads until {@code ok}, or fails after 3 s; false if the server hung up first. */
        boolean until(java.util.function.Predicate<RlogTestDecoder> ok) throws IOException {
            byte[] buf = new byte[4096];
            long until = System.currentTimeMillis() + 3000;
            while (!ok.test(decoder)) {
                if (System.currentTimeMillis() > until) throw new AssertionError("timed out");
                int n;
                try {
                    if (System.currentTimeMillis() - lastBeat > 200) {
                        socket.getOutputStream().write(new byte[] {6, 3, 2, 8});   // RLOG_HEARTBEAT_DATA
                        lastBeat = System.currentTimeMillis();
                    }
                    n = in.read(buf);
                } catch (SocketTimeoutException e) {
                    continue;
                } catch (IOException e) {
                    return false;                                          // reset by the server
                }
                if (n < 0) return false;
                decoder.feed(buf, n);
            }
            return true;
        }

        @Override public void close() throws IOException {
            socket.close();
        }
    }

    @Test public void advantageScopeGetsTheLogAndItsChanges() throws Exception {
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42"));
        MatchLog.Number angle = log.number("/Turret/AngleDeg", "deg");
        angle.set(41.5);
        log.pose("/Odometry/Robot").set(1, 2, 3);
        long until = System.currentTimeMillis() + 3000;                      // until the hub describes it
        while (hubs.hub.description().log != log && System.currentTimeMillis() < until) Thread.sleep(5);
        try (Client c = new Client()) {
            assertTrue(c.until(d -> Double.valueOf(41.5).equals(d.lastValue("/Turret/AngleDeg"))));
            assertEquals(Integer.valueOf(2), c.decoder.revision);
            assertEquals("Translation2d translation;Rotation2d rotation", c.decoder.schemas.get("Pose2d"));
            angle.set(-1);
            assertTrue(c.until(d -> Double.valueOf(-1).equals(d.lastValue("/Turret/AngleDeg"))));
            log.event("Support", "hello");
            assertTrue(c.until(d -> "Support: hello".equals(d.lastValue(MatchLog.EVENTS))));
            assertEquals(1, server.clients());
        }
    }

    @Test public void theNinthClientIsClosedAtOnce() throws Exception {
        Client[] clients = new Client[RlogServer.MAX_CLIENTS];
        try {
            for (int i = 0; i < clients.length; i++) {
                clients[i] = new Client();
                assertTrue(clients[i].until(d -> d.emptyFrames > 0));      // keepalives
            }
            try (Client extra = new Client()) {
                assertFalse(extra.until(d -> false));
            }
        } finally {
            for (Client c : clients) if (c != null) c.close();
        }
    }

    @Test public void aBusyPortIsRetriedNotThrown() throws Exception {
        ServerSocket blocker = new ServerSocket();
        blocker.bind(new InetSocketAddress("0.0.0.0", 0));
        int port = blocker.getLocalPort();
        HubThread other = new HubThread(100);
        RlogServer second = new RlogServer(port, other);
        try {
            second.start();
            Thread.sleep(300);
            assertTrue(second.isRunning());
            assertFalse(second.isListening());
            assertTrue(second.status(), second.status().contains("in use"));
            blocker.close();
            long until = System.currentTimeMillis() + 2 * RlogServer.RETRY_MS + 1000;
            while (!second.isListening() && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue(second.status(), second.isListening());
            assertEquals(port, second.localPort());
        } finally {
            second.stop();
            blocker.close();
        }
    }

    @Test public void stopDisconnectsAndReleasesThePort() throws Exception {
        int port = server.localPort();
        try (Client c = new Client()) {
            assertTrue(c.until(d -> d.emptyFrames > 0));
            server.stop();
            assertFalse(c.until(d -> false));
        }
        try (ServerSocket again = new ServerSocket()) {
            again.setReuseAddress(true);
            again.bind(new InetSocketAddress("0.0.0.0", port));
        }
    }
}
