package com.eclipse30618.ftc.diaglib.log;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Test;

public final class WpiLogWriterTest {
    private static byte[] b(int... v) {
        byte[] out = new byte[v.length];
        for (int i = 0; i < v.length; i++) out[i] = (byte) v[i];
        return out;
    }

    private static byte[] tail(ByteArrayOutputStream out, int from) {
        byte[] all = out.toByteArray();
        return Arrays.copyOfRange(all, from, all.length);
    }

    @Test public void headerIsMagicVersionOneAndTheExtraHeader() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new WpiLogWriter(out, "ab");
        assertArrayEquals(b('W', 'P', 'I', 'L', 'O', 'G', 0x00, 0x01, 2, 0, 0, 0, 'a', 'b'), out.toByteArray());
    }

    @Test public void startRecordMatchesTheSpecLayout() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WpiLogWriter w = new WpiLogWriter(out, "");
        assertEquals(1, w.startEntry("x", "double", "", 0x1234));
        // bit field: id 1 byte, size 1 byte, timestamp 2 bytes -> 0x10; id 0, size 24, ts 0x1234 LE.
        assertArrayEquals(b(0x10, 0x00, 24, 0x34, 0x12,
                0, 1, 0, 0, 0,              // start, entry id 1
                1, 0, 0, 0, 'x',            // name
                6, 0, 0, 0, 'd', 'o', 'u', 'b', 'l', 'e',
                0, 0, 0, 0), tail(out, 12));  // empty metadata
    }

    @Test public void dataRecordsUseTheFewestBytes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WpiLogWriter w = new WpiLogWriter(out, "");
        int id = w.startEntry("x", "double", "", 0);
        int at = out.size();
        w.appendDouble(id, 1.0, 0);
        assertArrayEquals(b(0x00, 1, 8, 0, 0, 0, 0, 0, 0, 0, 0xf0, 0x3f), tail(out, at));
        at = out.size();
        w.appendBoolean(id, true, 0x0102030405L);   // 5-byte timestamp -> bits 4..6 = 4
        assertArrayEquals(b(0x40, 1, 1, 0x05, 0x04, 0x03, 0x02, 0x01, 1), tail(out, at));
    }

    @Test public void finishAndMetadataRecords() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WpiLogWriter w = new WpiLogWriter(out, "");
        int id = w.startEntry("x", "int64", "", 0);
        int at = out.size();
        w.setMetadata(id, "m", 0);
        w.finishEntry(id, 0);
        assertArrayEquals(b(0x00, 0, 10, 0, 2, 1, 0, 0, 0, 1, 0, 0, 0, 'm',
                0x00, 0, 5, 0, 1, 1, 0, 0, 0), tail(out, at));
    }

    /** Every type, fixed timestamps. The same bytes are checked by the dashboards' readers. */
    static byte[] allTypes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WpiLogWriter w = new WpiLogWriter(out, "{\"diaglib\":\"golden\",\"opMode\":\"Golden\"}");
        int b = w.startEntry("/Shot/Ready", WpiLogWriter.BOOLEAN, "{\"unit\":\"\",\"policy\":\"on change\"}", 1000);
        int i = w.startEntry("/Auto/Step", WpiLogWriter.INT64, "", 1000);
        int f = w.startEntry("/F", WpiLogWriter.FLOAT, "", 1000);
        int d = w.startEntry("/Turret/TargetDeg", WpiLogWriter.DOUBLE, "{\"unit\":\"deg\",\"policy\":\"every loop\"}", 1000);
        int s = w.startEntry("/Events", WpiLogWriter.STRING, "", 1000);
        int da = w.startEntry("/DA", WpiLogWriter.DOUBLE_ARRAY, "", 1000);
        int ia = w.startEntry("/IA", WpiLogWriter.INT64_ARRAY, "", 1000);
        int ba = w.startEntry("/BA", WpiLogWriter.BOOLEAN_ARRAY, "", 1000);
        int sa = w.startEntry("/SA", WpiLogWriter.STRING_ARRAY, "", 1000);
        w.addStructSchema("Translation2d", "double x;double y", 1000);
        w.addStructSchema("Rotation2d", "double value", 1000);
        w.addStructSchema("Pose2d", "Translation2d translation;Rotation2d rotation", 1000);
        int p = w.startEntry("/Odometry/Robot", MatchLog.POSE_TYPE, "{\"unit\":\"m\",\"policy\":\"every loop\"}", 1000);
        for (int k = 0; k < 3; k++) {
            long t = 20_000L * (k + 1);
            w.appendBoolean(b, k % 2 == 0, t);
            w.appendInt64(i, -k, t);
            w.appendFloat(f, k + 0.5f, t);
            w.appendDouble(d, 12.5 * k, t);
            w.appendDoubles(p, new double[] {1.0 + k, 2.0, Math.PI / 2}, 3, t);
        }
        w.appendString(s, "Support: pose reset — ünïcode", 70_000);
        w.appendDoubles(da, new double[] {1.5, -2.5}, 2, 70_000);
        w.appendInt64Array(ia, new long[] {1, -1, Long.MAX_VALUE}, 70_000);
        w.appendBooleanArray(ba, new boolean[] {true, false}, 70_000);
        w.appendStringArray(sa, new String[] {"a", "", "ccc"}, 70_000);
        w.appendDouble(d, 99, 0x1_0000_0000L);    // a 5-byte timestamp (about 71 minutes)
        w.finishEntry(d, 0x1_0000_0001L);
        w.flush();
        return out.toByteArray();
    }

    /**
     * A {@code struct:Pose2d[]} record: WPILib's StructArrayLogEntry and AdvantageKit write the Pose2d structs
     * (x, y, rotation: three little-endian doubles) back to back, and AdvantageScope splits the payload by the
     * schema's 24 bytes. Checked byte for byte, then through MatchLog.
     */
    @Test public void poseArrayRecordsAreThePose2dStructsBackToBack() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WpiLogWriter w = new WpiLogWriter(out, "");
        int id = w.startEntry("/Auto/Path", MatchLog.POSES_TYPE, "", 0);
        int at = out.size();
        w.appendDoubles(id, new double[] {1.0, 2.0, 0.5, -1.0, 0.0, 3.0}, 6, 20_000);
        byte[] want = b(0x10, 1, 48, 0x20, 0x4e,                       // id 1, size 48, timestamp 20000 (2 bytes)
                0, 0, 0, 0, 0, 0, 0xf0, 0x3f,                           // x 1.0
                0, 0, 0, 0, 0, 0, 0x00, 0x40,                           // y 2.0
                0, 0, 0, 0, 0, 0, 0xe0, 0x3f,                           // heading 0.5
                0, 0, 0, 0, 0, 0, 0xf0, 0xbf,                           // x -1.0
                0, 0, 0, 0, 0, 0, 0x00, 0x00,                           // y 0.0
                0, 0, 0, 0, 0, 0, 0x08, 0x40);                          // heading 3.0
        assertArrayEquals(want, tail(out, at));

        File dir = Files.createTempDirectory("poses").toFile();
        MatchLog log = MatchLog.open(dir, "Golden", RunInfo.empty());
        log.poses("/Auto/Path").set(new double[] {1, -1}, new double[] {2, 0}, new double[] {0.5, 3}, 2);
        log.close();
        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        WpiLogTestReader.Record rec = r.only("/Auto/Path");
        assertEquals("struct:Pose2d[]", rec.entry.type);
        assertArrayEquals(Arrays.copyOfRange(want, 5, want.length), rec.payload);
        assertEquals("Translation2d translation;Rotation2d rotation", r.only("/.schema/struct:Pose2d").asString());
        assertTrue(r.entries.get("/.schema/struct:Pose2d").id < rec.entry.id);
        for (File f : dir.listFiles()) f.delete();
        dir.delete();
    }

    @Test public void goldenFileIsUnchanged() throws Exception {
        byte[] now = allTypes();
        String write = System.getProperty("diaglib.writeGolden");
        if (write != null) Files.write(new File(write, "all-types.wpilog").toPath(), now);
        try (InputStream in = getClass().getResourceAsStream("/golden/all-types.wpilog")) {
            assertTrue("missing golden/all-types.wpilog", in != null);
            ByteArrayOutputStream golden = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) golden.write(buf, 0, n);
            assertArrayEquals("writer output changed: if on purpose, regenerate the golden file", golden.toByteArray(), now);
        }
    }

    @Test public void goldenFileReadsBackAsWritten() throws Exception {
        WpiLogTestReader r = new WpiLogTestReader(allTypes());
        assertEquals(0x0100, r.version);
        assertFalse(r.truncated);
        assertEquals("{\"diaglib\":\"golden\",\"opMode\":\"Golden\"}", r.header);
        assertEquals(3, r.named("/Shot/Ready").size());
        assertEquals(-2, r.named("/Auto/Step").get(2).asLong());
        assertEquals(1.5f, r.named("/F").get(1).le().getFloat(), 0);
        assertEquals(25.0, r.named("/Turret/TargetDeg").get(2).asDouble(), 0);
        assertEquals(60_000, r.named("/Turret/TargetDeg").get(2).time);
        assertEquals("Support: pose reset — ünïcode", r.only("/Events").asString());
        assertEquals("double x;double y", r.only("/.schema/struct:Translation2d").asString());
        assertEquals("structschema", r.entries.get("/.schema/struct:Pose2d").type);
        WpiLogTestReader.Record pose = r.named("/Odometry/Robot").get(2);
        assertEquals(24, pose.payload.length);
        assertEquals(3.0, pose.asDouble(0), 0);
        assertEquals(Math.PI / 2, pose.asDouble(2), 0);
        WpiLogTestReader.Record sa = r.only("/SA");
        assertEquals(3, sa.le().getInt(0));
        assertEquals(Long.MAX_VALUE, r.only("/IA").le().getLong(16));
        assertEquals(0x1_0000_0000L, r.named("/Turret/TargetDeg").get(3).time);
        assertTrue(r.entries.get("/Turret/TargetDeg").finished);
    }
}
