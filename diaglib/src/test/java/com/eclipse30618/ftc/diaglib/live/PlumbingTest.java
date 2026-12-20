package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The server's plumbing without sockets: client queues, line reading, file copies, JSON. */
public final class PlumbingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static List<Object> drain(OutQueue q) throws InterruptedException {
        List<Object> out = new ArrayList<>();
        Object o;
        while ((o = q.take(0)) != null) out.add(o);
        return out;
    }

    @Test public void aFullQueueDropsDataAndEventsThenSaysHowMany() throws Exception {
        OutQueue q = new OutQueue(3);
        for (int i = 0; i < 5; i++) q.push("DATA " + i);
        assertEquals(2, q.dropped());
        assertEquals(3, q.size());
        assertEquals("DATA 0", q.take(0));
        q.push("DATA 5");
        List<Object> rest = drain(q);
        assertEquals("DATA 1", rest.get(0));
        assertEquals("DATA 2", rest.get(1));
        assertEquals("DROPPED 2", rest.get(2));
        assertEquals("DATA 5", rest.get(3));
        assertEquals(4, rest.size());
        q.push("DATA 6");
        assertEquals("DATA 6", q.take(0));                                 // reported once
        assertFalse(q.overflowed());
    }

    @Test public void repliesAreNeverDroppedButAClientThatStopsReadingIsCut() throws Exception {
        OutQueue q = new OutQueue(2);
        q.push("DATA 1");
        q.push("DATA 2");
        q.push("DATA 3");                                                  // dropped
        q.send("OK");
        q.send("TUNE a=1");
        assertFalse(q.overflowed());
        q.send("RUN {}");                                                  // the fifth: past 2 x capacity
        assertTrue(q.overflowed());
        assertSame(OutQueue.CLOSE, q.take(0));
        q.send("late");
        q.push("late");
        assertNull(q.take(0));
    }

    @Test public void aFileFollowsItsLine() throws Exception {
        OutQueue q = new OutQueue(4);
        File f = tmp.newFile("a.wpilog");
        q.sendFile("LOGDATA a.wpilog 0", f, 0);
        assertEquals("LOGDATA a.wpilog 0", q.take(0));
        OutQueue.FileSend s = (OutQueue.FileSend) q.take(0);
        assertEquals(f, s.file);
        assertEquals(0, s.size);
        assertEquals(0, q.size());
    }

    @Test public void closeWakesTheWriter() throws Exception {
        OutQueue q = new OutQueue(4);
        q.close();
        assertSame(OutQueue.CLOSE, q.take(1000));
    }

    @Test public void linesAreUtf8WithLfOrCrlf() throws Exception {
        LiveServer.LineReader r = reader("HOWDY\r\nSET /é=1\n\nlast", 100);
        assertEquals("HOWDY", r.next());
        assertEquals("SET /é=1", r.next());
        assertEquals("", r.next());
        assertEquals("last", r.next());                                    // no LF at the end
        assertNull(r.next());
    }

    @Test public void aLineOverTheLimitIsDiscardedAndReadingGoesOn() throws Exception {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 10; i++) b.append('x');
        LiveServer.LineReader r = reader("12345\r\n123456\n" + b + "\nPING\n", 5);
        assertEquals("12345", r.next());                                    // exactly the limit, plus a CR
        assertSame(LiveServer.LineReader.TOO_LONG, r.next());
        assertSame(LiveServer.LineReader.TOO_LONG, r.next());
        assertEquals("PING", r.next());
        assertNull(r.next());
    }

    private static LiveServer.LineReader reader(String text, int max) {
        return new LiveServer.LineReader(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), max);
    }

    @Test public void copySendsExactlyTheSizeAskedFor() throws Exception {
        File f = tmp.newFile("x.wpilog");
        byte[] data = new byte[10_000];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        Files.write(f.toPath(), data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(LiveServer.copy(f, 7_000, out, new byte[1024]));          // a file that has grown since
        assertEquals(7_000, out.size());
        assertEquals(data[6_999], out.toByteArray()[6_999]);
        out.reset();
        assertFalse(LiveServer.copy(f, 20_000, out, new byte[1024]));        // shrank: can't keep the count
        assertFalse(LiveServer.copy(new File(tmp.getRoot(), "gone.wpilog"), 1, out, new byte[8]));
    }

    @Test public void jsonEscapesAndNumbers() {
        StringBuilder b = new StringBuilder();
        Json.str(b, "a\"b\\c\nd\re\tf\u0000g\u001fh/é");
        assertEquals("\"a\\\"b\\\\c\\nd\\re\\tf\\u0000g\\u001fh/é\"", b.toString());
        assertEquals("null", Json.num(new StringBuilder(), Double.NaN).toString());
        assertEquals("null", Json.num(new StringBuilder(), Double.NEGATIVE_INFINITY).toString());
        assertEquals("3", Json.num(new StringBuilder(), 3.0).toString());
        assertEquals("-0.25", Json.num(new StringBuilder(), -0.25).toString());
        assertEquals("1.0E20", Json.num(new StringBuilder(), 1e20).toString());
    }

    @Test public void flatStringsAreReadFromRunHeaders() {
        String h = "{\"diaglib\":\"1.0\", \"opMode\":\"Qual2 \\\"T\\\" \\u00e9\",\"started\":\"x\"}";
        assertEquals("Qual2 \"T\" é", Json.flatString(h, "opMode"));
        assertEquals("x", Json.flatString(h, "started"));
        assertEquals("", Json.flatString(h, "missing"));
        assertEquals("", Json.flatString("not json", "opMode"));
        assertEquals("", Json.flatString("{\"opMode\":3}", "opMode"));
        assertEquals("", Json.flatString("{\"opMode\":\"unterminated", "opMode"));
        assertEquals("", Json.flatString(null, "opMode"));
    }

    @Test public void logNamesThatCannotLeaveTheFolder() {
        assertTrue(LogFiles.validName("2026_12_20__14_03_11__Qual2_TeleOp.wpilog"));
        assertTrue(LogFiles.validName("a b.wpilog"));
        for (String bad : new String[] {null, "", ".wpilog", "..wpilog", "../a.wpilog", "a/b.wpilog", "a\\b.wpilog",
                "/a.wpilog", "a.wpilog/", "a.WPILOG", "a.txt", "a\u0000.wpilog", "a\n.wpilog", "c:a.wpilog"}) {
            assertFalse(String.valueOf(bad), LogFiles.validName(bad));
        }
    }
}
