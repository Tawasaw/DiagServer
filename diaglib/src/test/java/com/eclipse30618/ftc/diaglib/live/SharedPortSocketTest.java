package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.LimelightTunnel;
import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link SharedPort} over real sockets on 127.0.0.1 (any free port, the default 700 ms sort timeout): the RLOG
 * server and a Limelight tunnel (to a {@link FakeLimelight}) on one port, as on the robot's 5800. Needs local
 * sockets: skip it where they are blocked (SKIP=...SocketTest).
 */
public final class SharedPortSocketTest {
    private static final byte[] HEARTBEAT = {6, 3, 2, 8};

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private SharedPort port;
    private HubThread hubs;
    private RlogServer rlog;
    private FakeLimelight camera;
    private LimelightTunnel tunnel;
    private MatchLog log;
    private final List<Socket> sockets = new ArrayList<>();

    @Before public void setUp() throws Exception {
        port = new SharedPort(0);
        hubs = new HubThread(100);
        rlog = new RlogServer(port, hubs, RlogServer.QUEUE_FRAMES, RlogServer.HEARTBEAT_TIMEOUT_NS);
        camera = new FakeLimelight();
        tunnel = new LimelightTunnel(port, "127.0.0.1", camera.port());
    }

    @After public void tearDown() throws Exception {
        for (Socket s : sockets) s.close();
        if (tunnel != null) tunnel.close();
        rlog.stop();
        if (camera != null) camera.close();
        if (log != null) log.close();
    }

    private void waitListening() throws InterruptedException {
        long until = System.currentTimeMillis() + 3000;
        while (!port.isListening() && System.currentTimeMillis() < until) Thread.sleep(10);
        assertTrue(String.valueOf(port.problem()), port.isListening());
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.ISO_8859_1); }

    /** AdvantageScope: connects, then a heartbeat every {@code beatMs} (its first one after {@code firstMs}). */
    private final class Scope {
        final Socket socket;
        final InputStream in;
        final RlogTestDecoder decoder = new RlogTestDecoder();
        final long connectedAt = System.currentTimeMillis();
        long firstFrameMs = -1;
        private long nextBeat;

        Scope(long firstMs) throws IOException {
            socket = new Socket("127.0.0.1", port.localPort());
            sockets.add(socket);
            socket.setSoTimeout(50);
            in = socket.getInputStream();
            nextBeat = connectedAt + firstMs;
        }

        /** Reads until {@code ok}, or fails after 3 s (AdvantageScope's data timeout); false if hung up. */
        boolean until(java.util.function.Predicate<RlogTestDecoder> ok) throws IOException {
            byte[] buf = new byte[4096];
            long until = System.currentTimeMillis() + 3000;
            while (!ok.test(decoder)) {
                if (System.currentTimeMillis() > until) throw new AssertionError("timed out");
                if (System.currentTimeMillis() >= nextBeat) {
                    socket.getOutputStream().write(HEARTBEAT);
                    nextBeat = System.currentTimeMillis() + 500;
                }
                int n;
                try {
                    n = in.read(buf);
                } catch (SocketTimeoutException e) {
                    continue;
                } catch (IOException e) {
                    return false;
                }
                if (n < 0) return false;
                if (firstFrameMs < 0) firstFrameMs = System.currentTimeMillis() - connectedAt;
                decoder.feed(buf, n);
            }
            return true;
        }
    }

    @Test public void advantageScopeAndTheLimelightPictureShareThePort() throws Exception {
        rlog.start();
        tunnel.start();
        waitListening();
        assertEquals(port.localPort(), rlog.localPort());
        assertTrue(rlog.status(), rlog.status().contains("shared with Limelight"));
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42"));
        log.number("/Turret/AngleDeg", "deg").set(41.5);
        long until = System.currentTimeMillis() + 3000;
        while (hubs.hub.description().log != log && System.currentTimeMillis() < until) Thread.sleep(5);

        Scope scope = new Scope(200);
        assertTrue(scope.until(d -> Double.valueOf(41.5).equals(d.lastValue("/Turret/AngleDeg"))));
        assertEquals(Integer.valueOf(2), scope.decoder.revision);

        byte[] request = ascii("GET /stream.mjpg HTTP/1.1\r\nHost: 192.168.43.1:5800\r\nAccept: */*\r\n\r\n");
        String reply = FakeLimelight.get(port.localPort(), new byte[][] {request});
        assertTrue(reply, reply.startsWith("HTTP/1.0 200 OK") && reply.endsWith(FakeLimelight.BODY));
        assertArrayEquals(request, camera.request(2000));                 // byte for byte

        byte[] split = ascii("GET /x HTTP/1.1\r\n\r\n");                  // "G", then the rest
        reply = FakeLimelight.get(port.localPort(), new byte[][] {ascii("G"), ascii("ET /x HTTP/1.1\r\n\r\n")});
        assertTrue(reply, reply.endsWith(FakeLimelight.BODY));
        assertArrayEquals(split, camera.request(2000));

        int seen = scope.decoder.frames;
        assertTrue(scope.until(d -> d.frames > seen));                     // RLOG unaffected
        assertEquals(1, rlog.clients());
    }

    @Test public void aSilentClientGetsRlogWellInsideAdvantageScopesTimeout() throws Exception {
        rlog.start();
        tunnel.start();
        waitListening();
        Scope scope = new Scope(10_000);                                   // no heartbeat for now
        assertTrue(scope.until(d -> d.frames + d.emptyFrames > 0));
        assertTrue(scope.firstFrameMs + " ms", scope.firstFrameMs >= SharedPort.SORT_TIMEOUT_MS - 20);
        assertTrue(scope.firstFrameMs + " ms", scope.firstFrameMs < 2000);
    }

    @Test public void theHeartbeatIsSortedWithoutWaitingForTheTimeout() throws Exception {
        rlog.start();
        waitListening();
        Scope scope = new Scope(0);
        assertTrue(scope.until(d -> d.frames + d.emptyFrames > 0));
        assertTrue(scope.firstFrameMs + " ms", scope.firstFrameMs < SharedPort.SORT_TIMEOUT_MS / 2);
    }

    @Test public void httpWithoutTheTunnelGets503AndWithoutRlogTheScopeIsClosed() throws Exception {
        rlog.start();
        waitListening();
        String reply = FakeLimelight.get(port.localPort(), new byte[][] {ascii("GET / HTTP/1.1\r\nHost: x\r\n\r\n")});
        assertTrue(reply, reply.startsWith("HTTP/1.1 503 "));
        assertTrue(reply, reply.endsWith(SharedPort.INACTIVE + "\n"));
        assertEquals(null, camera.request(100));

        tunnel.start();
        rlog.stop();
        assertTrue(port.isOn());                                           // the tunnel still needs it
        waitListening();
        Scope scope = new Scope(0);
        assertFalse(scope.until(d -> false));                              // closed
        reply = FakeLimelight.get(port.localPort(), new byte[][] {ascii("GET / HTTP/1.1\r\n\r\n")});
        assertTrue(reply, reply.endsWith(FakeLimelight.BODY));
    }

    @Test public void manySilentClientsDontHoldUpAdvantageScope() throws Exception {
        rlog.start();
        tunnel.start();
        waitListening();
        for (int i = 0; i < SharedPort.MAX_SORTING - 2; i++) sockets.add(new Socket("127.0.0.1", port.localPort()));
        Thread.sleep(50);
        Scope scope = new Scope(0);
        assertTrue(scope.until(d -> d.frames + d.emptyFrames > 0));
        assertTrue(scope.firstFrameMs + " ms", scope.firstFrameMs < SharedPort.SORT_TIMEOUT_MS / 2);
        String reply = FakeLimelight.get(port.localPort(), new byte[][] {ascii("GET / HTTP/1.1\r\n\r\n")});
        assertTrue(reply, reply.endsWith(FakeLimelight.BODY));
    }

    @Test public void closingBothReleasesThePortAndABusyPortIsRetried() throws Exception {
        rlog.start();
        tunnel.start();
        waitListening();
        int bound = port.localPort();
        tunnel.close();
        assertTrue(port.isListening());
        rlog.stop();
        assertFalse(port.isOn());
        assertFalse(port.isListening());
        try (ServerSocket again = new ServerSocket()) {
            again.setReuseAddress(true);
            again.bind(new InetSocketAddress("0.0.0.0", bound));
        }

        ServerSocket blocker = new ServerSocket();
        blocker.bind(new InetSocketAddress("0.0.0.0", 0));
        SharedPort busy = new SharedPort(blocker.getLocalPort());
        RlogServer second = new RlogServer(busy, new HubThread(100), RlogServer.QUEUE_FRAMES,
                RlogServer.HEARTBEAT_TIMEOUT_NS);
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
        } finally {
            second.stop();
            blocker.close();
        }
    }
}
