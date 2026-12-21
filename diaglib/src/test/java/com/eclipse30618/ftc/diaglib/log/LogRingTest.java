package com.eclipse30618.ftc.diaglib.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class LogRingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private LogRing ring(String name, String header) throws Exception {
        return new LogRing(tmp.newFile(name), header, 0);
    }

    @Test public void valuesReachTheFileInOrderWithMicrosecondTimes() throws Exception {
        LogRing ring = ring("a.wpilog", "{\"opMode\":\"Test\"}");
        int x = ring.start("/Turret/TargetDeg", WpiLogWriter.DOUBLE, "{\"unit\":\"deg\"}");
        for (int i = 0; i < 1000; i++) ring.putDouble(x, i * 0.5, 1000L * i);
        ring.close();
        assertNull(ring.error());
        WpiLogTestReader r = new WpiLogTestReader(ring.file().toPath());
        assertEquals("{\"opMode\":\"Test\"}", r.header);
        List<WpiLogTestReader.Record> values = r.named("/Turret/TargetDeg");
        assertEquals(1000, values.size());
        assertEquals("double", values.get(0).entry.type);
        assertEquals("{\"unit\":\"deg\"}", values.get(0).entry.metadata);
        for (int i = 0; i < 1000; i++) {
            assertEquals(i * 0.5, values.get(i).asDouble(), 0);
            assertEquals(i, values.get(i).time);       // ns -> us
        }
        assertFalse(r.truncated);
        assertEquals(0, ring.dropped());
        assertEquals(1000, ring.pushed());
        assertEquals(1000, ring.written());
    }

    @Test public void everyKindRoundTrips() throws Exception {
        LogRing ring = ring("b.wpilog", "");
        ring.putBoolean(ring.start("/b", WpiLogWriter.BOOLEAN, ""), true, 10_000);
        ring.putInt64(ring.start("/i", WpiLogWriter.INT64, ""), -7, 11_000);
        ring.putString(ring.start("/s", WpiLogWriter.STRING, ""), "Support: reset", 12_000);
        ring.putEvent(ring.start("/e", WpiLogWriter.STRING, ""), "START", 13_000);
        ring.schema("Rotation2d", "double value");
        ring.putPose(ring.start("/p", MatchLog.POSE_TYPE, ""), 1, 2, 3, 14_000);
        ring.close();
        WpiLogTestReader r = new WpiLogTestReader(ring.file().toPath());
        assertTrue(r.only("/b").asBoolean());
        assertEquals(-7, r.only("/i").asLong());
        assertEquals("Support: reset", r.only("/s").asString());
        assertEquals("START", r.only("/e").asString());
        assertEquals("double value", r.only("/.schema/struct:Rotation2d").asString());
        WpiLogTestReader.Record p = r.only("/p");
        assertEquals(3.0, p.asDouble(2), 0);
        assertEquals(14, p.time);
    }

    @Test public void twoThreadsLoggingAtOnceLoseNothingAndKeepOrder() throws Exception {
        LogRing ring = ring("c.wpilog", "");
        int a = ring.start("/a", WpiLogWriter.INT64, ""), b = ring.start("/b", WpiLogWriter.INT64, "");
        Thread other = new Thread(() -> { for (int i = 0; i < 5000; i++) { ring.putInt64(b, i, i); if (i % 500 == 0) Thread.yield(); } });
        other.start();
        for (int i = 0; i < 5000; i++) { ring.putInt64(a, i, i); if (i % 500 == 0) Thread.yield(); }
        other.join();
        ring.close();
        WpiLogTestReader r = new WpiLogTestReader(ring.file().toPath());
        List<WpiLogTestReader.Record> ra = r.named("/a"), rb = r.named("/b");
        assertEquals(10000 - ring.dropped(), ra.size() + rb.size());
        for (int i = 1; i < ra.size(); i++) assertTrue(ra.get(i).asLong() > ra.get(i - 1).asLong());
        for (int i = 1; i < rb.size(); i++) assertTrue(rb.get(i).asLong() > rb.get(i - 1).asLong());
    }

    @Test public void aFullRingDropsAndCountsInsteadOfWaiting() throws Exception {
        LogRing ring = ring("d.wpilog", "");
        int x = ring.start("/x", WpiLogWriter.DOUBLE, "");
        long t0 = System.nanoTime();
        for (int i = 0; i < LogRing.CAPACITY * 4; i++) ring.putDouble(x, i, i);
        assertTrue("never blocks", System.nanoTime() - t0 < 2_000_000_000L);
        ring.close();
        WpiLogTestReader r = new WpiLogTestReader(ring.file().toPath());
        assertEquals(LogRing.CAPACITY * 4, r.named("/x").size() + ring.dropped());
        assertTrue(ring.peakDepth() <= LogRing.CAPACITY);
    }

    @Test public void entriesStartedWhileTheRingIsFullAreStillStarted() throws Exception {
        LogRing ring = ring("f.wpilog", "");
        int x = ring.start("/x", WpiLogWriter.DOUBLE, "");
        for (int i = 0; i < LogRing.CAPACITY * 2; i++) ring.putDouble(x, i, i);
        int late = ring.start("/late", WpiLogWriter.DOUBLE, "");
        ring.putDouble(late, 5, 5);           // may be dropped, but its entry must exist
        ring.close();
        WpiLogTestReader r = new WpiLogTestReader(ring.file().toPath());   // throws on a record without a start
        assertNotNull(r.entries.get("/late"));
    }

    @Test public void valuesPushedRightBeforeCloseAreKept() throws Exception {
        for (int round = 0; round < 20; round++) {
            LogRing ring = ring("g" + round + ".wpilog", "");
            int x = ring.start("/x", WpiLogWriter.INT64, "");
            for (int i = 0; i < 300; i++) ring.putInt64(x, i, i);
            ring.close();
            assertEquals(300, new WpiLogTestReader(ring.file().toPath()).named("/x").size());
        }
    }

    @Test public void valuesAfterCloseAreRefused() throws Exception {
        LogRing ring = ring("h.wpilog", "");
        int x = ring.start("/x", WpiLogWriter.INT64, "");
        ring.close();
        ring.putInt64(x, 1, 1);
        assertEquals(0, ring.pushed());
        assertEquals(0, new WpiLogTestReader(ring.file().toPath()).named("/x").size());
    }

    @Test public void aFileCutShortStillReadsUpToItsLastWholeRecord() throws Exception {
        LogRing ring = ring("e.wpilog", "");
        int x = ring.start("/x", WpiLogWriter.DOUBLE, "");
        for (int i = 0; i < 100; i++) ring.putDouble(x, i, i);
        ring.close();
        byte[] all = Files.readAllBytes(ring.file().toPath());
        File cut = tmp.newFile("cut.wpilog");
        Files.write(cut.toPath(), Arrays.copyOf(all, all.length - 5));
        WpiLogTestReader r = new WpiLogTestReader(cut.toPath());
        assertTrue(r.truncated);
        assertEquals(99, r.named("/x").size());
    }

    @Test public void anUnwritableFileReportsAnErrorInsteadOfThrowing() throws Exception {
        LogRing ring = new LogRing(new File(tmp.getRoot(), "no/such/folder/x.wpilog"), "", 0);
        ring.putDouble(ring.start("/x", WpiLogWriter.DOUBLE, ""), 1, 1);
        ring.close();
        assertNotNull(ring.error());
    }

    @Test public void metadataChangesReplaceAnUnwrittenStartOrFollowAWrittenOne() throws Exception {
        LogRing ring = ring("m.wpilog", "");
        int a = ring.start("/a", WpiLogWriter.DOUBLE, "{\"unit\":\"\"}");
        ring.putDouble(a, 1, 1000);
        long until = System.nanoTime() + 2_000_000_000L;
        while (ring.written() < 1 && System.nanoTime() < until) Thread.sleep(1);
        assertEquals(1, ring.written());                                  // /a's start is in the file
        ring.metadata(a, "{\"unit\":\"\",\"decimals\":3}");
        ring.metadata(a, "{\"unit\":\"\",\"decimals\":4}");             // unwritten change: replaced
        ring.putDouble(a, 2, 2000);
        ring.close();
        ring.metadata(a, "{\"closed\":true}");                             // ignored once closing
        WpiLogTestReader r = new WpiLogTestReader(ring.file().toPath());
        WpiLogTestReader.Entry e = r.entries.get("/a");
        assertTrue(e.metadataChanges >= 1 && e.metadataChanges <= 2);
        assertEquals("{\"unit\":\"\",\"decimals\":4}", e.metadata);
        assertEquals(2, r.named("/a").size());
    }
}
