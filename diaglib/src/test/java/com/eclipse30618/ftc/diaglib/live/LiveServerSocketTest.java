package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The live server over real sockets on 127.0.0.1 (any free port). Needs a network stack that allows local
 * sockets: skip it where sockets are blocked (SKIP=...SocketTest in the no-Gradle build).
 */
public final class LiveServerSocketTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private LiveServer server;
    private MatchLog log;

    @Before public void setUp() throws Exception {
        server = new LiveServer(0, tmp.getRoot(), 100);
        server.start();
        long until = System.currentTimeMillis() + 3000;
        while (!server.isListening() && System.currentTimeMillis() < until) Thread.sleep(10);
        assertTrue(server.status(), server.isListening());
    }

    @After public void tearDown() {
        server.stop();
        if (log != null) log.close();
    }

    /** A client with a byte-exact reader (LOGDATA is followed by raw bytes). */
    private final class Client implements AutoCloseable {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Client() throws IOException {
            socket = new Socket("127.0.0.1", server.localPort());
            socket.setSoTimeout(3000);
            in = socket.getInputStream();
            out = socket.getOutputStream();
        }

        void say(String line) throws IOException {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        String line() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != '\n') {
                if (c < 0) return b.size() == 0 ? null : b.toString("UTF-8");
                b.write(c);
            }
            return b.toString("UTF-8");
        }

        /** The next line starting with {@code prefix}, skipping pushes. */
        String next(String prefix) throws IOException {
            String l;
            while ((l = line()) != null) if (l.startsWith(prefix)) return l;
            return null;
        }

        byte[] bytes(int n) throws IOException {
            byte[] b = new byte[n];
            int got = 0;
            while (got < n) {
                int r = in.read(b, got, n - got);
                if (r < 0) throw new IOException("ended after " + got);
                got += r;
            }
            return b;
        }

        @Override public void close() throws IOException {
            socket.close();
        }
    }

    @Test public void howdySubscribeTuneAndEvents() throws Exception {
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42"));
        MatchLog.Number angle = log.number("/Turret/AngleDeg", "deg");
        final double[] p = {0.01};
        log.tunable("/Shooter/P", "", 0, 1, () -> p[0], v -> p[0] = v);
        angle.set(41.5);
        long until = System.currentTimeMillis() + 3000;                      // until the hub describes it
        while (server.hub().description().log != log && System.currentTimeMillis() < until) Thread.sleep(5);
        assertTrue(server.hub().description().log == log);
        try (Client c = new Client()) {
            c.say("HOWDY");
            JSONObject d = new JSONObject(c.next("DESCRIBE ").substring(9));
            assertEquals(3, d.getInt("protocol_version"));
            assertEquals("Qual2 TeleOp", d.getJSONObject("run").getString("opMode"));
            assertEquals(3, d.getJSONArray("channels").length());

            c.say("SUB /Turret/AngleDeg,/Shooter/P rate=50");
            assertEquals("OK", c.line());
            String data = c.next("DATA ");
            assertTrue(data, data.matches("DATA \\d+,41\\.5,0\\.01"));

            c.say("SET /Shooter/P=0.5");
            assertEquals("OK", c.next("OK"));
            assertEquals("TUNE /Shooter/P=0.5", c.next("TUNE "));
            assertEquals(0.5, p[0], 0);

            log.event("Support", "hello");
            String e;
            do {
                e = c.next("EVENT ");                                      // after the Tune event
            } while (e != null && !e.endsWith(" Support: hello"));
            assertTrue(e != null);
            assertTrue(c.next("DATA ").endsWith(",0.5"));
        }
    }

    @Test public void getlogSendsExactBytesThenLinesResume() throws Exception {
        MatchLog done = MatchLog.open(tmp.getRoot(), "Done", RunInfo.of("RED", "b"));
        MatchLog.Number n = done.number("/A/B", "");
        for (int i = 0; i < 1000; i++) n.set(i);
        done.close();
        byte[] file = Files.readAllBytes(done.file().toPath());
        try (Client c = new Client()) {
            c.say("GETLOG " + done.file().getName());
            assertEquals("LOGDATA " + done.file().getName() + " " + file.length, c.line());
            assertTrue(java.util.Arrays.equals(file, c.bytes(file.length)));
            c.say("PING after");
            assertEquals("PONG after", c.line());
            c.say("GETLOG ../" + done.file().getName());
            assertTrue(c.line().startsWith("ERR invalid"));
        }
    }

    @Test public void severalClientsDisconnectsAndTheLimit() throws Exception {
        Client[] clients = new Client[LiveServer.MAX_CLIENTS];
        try {
            for (int i = 0; i < clients.length; i++) {
                clients[i] = new Client();
                clients[i].say("PING " + i);
                assertEquals("PONG " + i, clients[i].line());
            }
            assertEquals(LiveServer.MAX_CLIENTS, server.clients());
            try (Client extra = new Client()) {
                assertEquals("ERR busy too many clients", extra.line());
                assertNull(extra.line());
            }
            clients[0].close();
            long until = System.currentTimeMillis() + 2000;
            while (server.clients() == LiveServer.MAX_CLIENTS && System.currentTimeMillis() < until) Thread.sleep(10);
            assertEquals(LiveServer.MAX_CLIENTS - 1, server.clients());
            clients[0] = new Client();
            clients[0].say("PING again");
            assertEquals("PONG again", clients[0].line());
        } finally {
            for (Client c : clients) if (c != null) c.close();
        }
    }

    @Test public void malformedAndLongLinesKeepTheConnection() throws Exception {
        try (Client c = new Client()) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < LiveServer.MAX_LINE_BYTES + 10; i++) b.append('x');
            c.say(b.toString());
            assertEquals("ERR invalid line too long", c.line());
            c.out.write(new byte[] {(byte) 0xff, (byte) 0xfe, '\n'});         // not UTF-8
            c.out.flush();
            assertTrue(c.line().startsWith("ERR unknown"));
            c.say("SUB ALL rate=zero");
            assertTrue(c.line().startsWith("ERR invalid"));
            c.say("HOWDY\r");
            assertTrue(c.line().startsWith("DESCRIBE "));
        }
    }

    @Test public void aBusyPortIsRetriedNotThrown() throws Exception {
        ServerSocket blocker = new ServerSocket();
        blocker.bind(new InetSocketAddress("0.0.0.0", 0));
        int port = blocker.getLocalPort();
        LiveServer second = new LiveServer(port, tmp.getRoot(), 100);
        try {
            second.start();
            Thread.sleep(300);
            assertTrue(second.isRunning());
            assertFalse(second.isListening());
            assertTrue(second.status(), second.status().contains("in use"));
            blocker.close();
            long until = System.currentTimeMillis() + 2 * LiveServer.RETRY_MS + 1000;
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
            c.say("PING");
            assertEquals("PONG", c.line());
            server.stop();
            assertNull(c.line());
        }
        try (ServerSocket again = new ServerSocket()) {
            again.setReuseAddress(true);
            again.bind(new InetSocketAddress("0.0.0.0", port));
        }
    }
}
