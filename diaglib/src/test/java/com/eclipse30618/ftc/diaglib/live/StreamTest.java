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
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The server's real threads (hub, per-client reader and writer) over in-memory pipes instead of sockets, so
 * they run where sockets are blocked. {@link LiveServerSocketTest} covers the sockets themselves.
 */
public final class StreamTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private LiveServer server;
    private MatchLog log;

    @Before public void setUp() {
        server = new LiveServer(0, tmp.getRoot(), 100);    // where sockets are blocked it just keeps retrying the bind
        server.start();
    }

    @After public void tearDown() {
        server.stop();
        if (log != null) log.close();
    }

    /** A client wired to the server through two pipes. */
    private final class Pipe implements AutoCloseable {
        final PipedOutputStream toServer = new PipedOutputStream();
        final PipedInputStream serverIn;
        final PipedOutputStream serverOut = new PipedOutputStream();
        final PipedInputStream fromServer;
        final boolean accepted;

        Pipe() throws IOException {
            serverIn = new PipedInputStream(toServer, 1 << 16);
            fromServer = new PipedInputStream(serverOut, 1 << 16);
            accepted = server.connect(serverIn, serverOut, () -> {
                serverIn.close();
                serverOut.close();
            });
        }

        void say(String line) throws IOException {
            toServer.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            toServer.flush();
        }

        String line() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            long until = System.currentTimeMillis() + 3000;
            while (true) {
                int c;
                try {
                    c = fromServer.read();
                } catch (IOException e) {
                    c = -1;                                                  // the server's end is gone
                }
                if (c < 0) return b.size() == 0 ? null : b.toString("UTF-8");
                if (c == '\n') return b.toString("UTF-8");
                b.write(c);
                if (System.currentTimeMillis() > until) throw new AssertionError("no LF: " + b);
            }
        }

        String next(String prefix) throws IOException {
            String l;
            while ((l = line()) != null) if (l.startsWith(prefix)) return l;
            return null;
        }

        byte[] bytes(int n) throws IOException {
            byte[] b = new byte[n];
            int got = 0;
            while (got < n) {
                int r = fromServer.read(b, got, n - got);
                if (r < 0) throw new IOException("ended after " + got);
                got += r;
            }
            return b;
        }

        @Override public void close() throws IOException {
            toServer.close();
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier ok, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + 3000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > until) throw new AssertionError("timed out: " + what);
            Thread.sleep(5);
        }
    }

    @Test public void aWholeSessionThroughTheServersThreads() throws Exception {
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42"));   // attaches: the server runs
        MatchLog.Number angle = log.number("/Turret/AngleDeg", "deg");
        final double[] p = {0.01};
        log.tunable("/Shooter/P", "", 0, 1, () -> p[0], v -> p[0] = v);
        angle.set(41.5);
        long until = System.currentTimeMillis() + 3000;                      // until the hub describes it
        while (server.hub().description().log != log && System.currentTimeMillis() < until) Thread.sleep(5);
        assertTrue(server.hub().description().log == log);
        try (Pipe c = new Pipe()) {
            assertTrue(c.accepted);
            c.say("HOWDY");
            JSONObject d = new JSONObject(c.next("DESCRIBE ").substring(9));
            assertEquals("Qual2 TeleOp", d.getJSONObject("run").getString("opMode"));
            assertEquals(3, d.getJSONArray("channels").length());
            assertFalse(d.getJSONArray("tunables").getJSONObject(0).getBoolean("readonly"));

            c.say("SUB /Turret/AngleDeg,/Shooter/P rate=50");
            assertEquals("OK", c.line());
            assertTrue(c.next("DATA ").matches("DATA \\d+,41\\.5,0\\.01"));

            c.say("SET /Shooter/P=0.5");
            assertEquals("OK", c.next("OK"));
            assertEquals("TUNE /Shooter/P=0.5", c.next("TUNE "));
            assertEquals(0.5, p[0], 0);

            log.event("Support", "hello");
            String e;
            do {
                e = c.next("EVENT ");
            } while (e != null && !e.endsWith(" Support: hello"));
            assertTrue(e != null);

            log.close();
            assertEquals("RUN {\"opMode\":\"Qual2 TeleOp\",\"phase\":\"STOP\"}", c.next("RUN "));
            assertTrue(new JSONObject(c.next("DESCRIBE ").substring(9)).isNull("run"));
        }
    }

    @Test public void getlogSendsExactBytesThenLinesResume() throws Exception {
        MatchLog done = MatchLog.open(tmp.getRoot(), "Done", RunInfo.of("RED", "b"));
        MatchLog.Number n = done.number("/A/B", "");
        for (int i = 0; i < 5000; i++) n.set(i);
        done.close();
        byte[] file = Files.readAllBytes(done.file().toPath());
        assertTrue(file.length > 1 << 16);                                 // bigger than the pipe and the buffers
        try (Pipe c = new Pipe()) {
            c.say("GETLOG " + done.file().getName());
            assertEquals("LOGDATA " + done.file().getName() + " " + file.length, c.line());
            assertTrue(Arrays.equals(file, c.bytes(file.length)));
            c.say("PING after");
            assertEquals("PONG after", c.line());
        }
    }

    @Test public void theNinthClientIsTurnedAway() throws Exception {
        Pipe[] pipes = new Pipe[LiveServer.MAX_CLIENTS];
        try {
            for (int i = 0; i < pipes.length; i++) {
                pipes[i] = new Pipe();
                pipes[i].say("PING " + i);
                assertEquals("PONG " + i, pipes[i].line());
            }
            assertEquals(LiveServer.MAX_CLIENTS, server.clients());
            try (Pipe extra = new Pipe()) {
                assertFalse(extra.accepted);
                assertEquals("ERR busy too many clients", extra.line());
                assertNull(extra.line());
            }
            pipes[0].close();                                                // a client leaves
            waitFor(() -> server.clients() == LiveServer.MAX_CLIENTS - 1, "disconnect");
            pipes[0] = new Pipe();
            assertTrue(pipes[0].accepted);
            pipes[0].say("PING again");
            assertEquals("PONG again", pipes[0].line());
        } finally {
            for (Pipe p : pipes) if (p != null) p.close();
        }
    }

    @Test public void aClientThatStopsReadingIsCutOffAndTheOthersCarryOn() throws Exception {
        log = MatchLog.open(tmp.getRoot(), "T", RunInfo.of("RED", "b"));
        try (Pipe stuck = new Pipe(); Pipe fine = new Pipe()) {
            stuck.say("HOWDY");
            fine.say("HOWDY");
            assertTrue(fine.next("DESCRIBE ") != null);
            for (int i = 0; i < 3 * LiveServer.QUEUE_LINES; i++) log.event("Spam", "number " + i);   // never blocks
            try {
                // More replies than the pipe (64 KB) plus twice the queue can hold: the server must hang up.
                for (int i = 0; i < 16 * LiveServer.QUEUE_LINES; i++) stuck.say("PING " + i);
            } catch (IOException cutOff) {
                // the server closed its end
            }
            waitFor(() -> server.clients() == 1, "the stuck client is dropped: " + server.status());
            fine.say("PING still here");
            assertEquals("PONG still here", fine.next("PONG still"));
            assertTrue(server.status(), server.status().contains("1 client"));
        }
    }

    @Test public void statusSaysWhatIsGoingOn() throws Exception {
        assertTrue(server.status(), server.status().startsWith("on"));
        server.stop();
        assertEquals("off", server.status());
    }
}
