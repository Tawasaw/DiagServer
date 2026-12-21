package com.eclipse30618.ftc.diaglib.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.qualcomm.robotcore.eventloop.opmode.Autonomous;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
import java.io.File;
import java.util.List;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class MatchLogTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private MatchLog open() {
        return MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42").with("git", "abc123"));
    }

    private static WpiLogTestReader read(MatchLog log) throws Exception {
        return new WpiLogTestReader(log.file().toPath());
    }

    @Test public void fileIsNamedByTimeAndOpModeAndHeaderHoldsTheRun() throws Exception {
        MatchLog log = open();
        log.close();
        assertTrue(log.file().getName().matches("\\d{4}_\\d\\d_\\d\\d__\\d\\d_\\d\\d_\\d\\d__Qual2_TeleOp\\.wpilog"));
        WpiLogTestReader r = read(log);
        JSONObject h = new JSONObject(r.header);
        assertEquals(MatchLog.VERSION, h.getString("diaglib"));
        assertEquals("Qual2 TeleOp", h.getString("opMode"));
        assertEquals("RED", h.getString("alliance"));
        assertEquals("abc123", h.getString("git"));
        assertEquals("b42", r.only("/Metadata/build").asString());
        assertNull(log.error());
    }

    @Test public void twoLogsInTheSameSecondGetDifferentFiles() {
        MatchLog a = open(), b = open();
        a.close();
        b.close();
        assertFalse(a.file().equals(b.file()));
    }

    @Test public void numbersAreWrittenEveryLoopWithTheirUnit() throws Exception {
        MatchLog log = open();
        MatchLog.Number n = log.number("/Turret/TargetDeg", "deg");
        for (int i = 0; i < 5; i++) n.set(10);
        assertEquals(10, n.get(), 0);
        log.close();
        List<WpiLogTestReader.Record> r = read(log).named("/Turret/TargetDeg");
        assertEquals(5, r.size());
        assertEquals(new JSONObject("{\"unit\":\"deg\",\"policy\":\"every loop\"}").toString(),
                new JSONObject(r.get(0).entry.metadata).toString());
    }

    @Test public void flagsIntegersAndTextAreWrittenOnChange() throws Exception {
        MatchLog log = open();
        MatchLog.Flag f = log.flag("/Shot/Ready");
        MatchLog.Int step = log.integer("/Auto/Step", "");
        MatchLog.Text mode = log.text("/Shot/Mode");
        boolean[] flags = {false, false, true, true, false};
        String[] modes = {"PINPOINT", "PINPOINT", "CAMERA", "CAMERA", "PINPOINT"};
        for (int i = 0; i < 5; i++) {
            f.set(flags[i]);
            step.set(i / 2);
            mode.set(new String(modes[i]));    // equal text, new object: still no write
        }
        log.close();
        WpiLogTestReader r = read(log);
        assertEquals(3, r.named("/Shot/Ready").size());
        assertEquals(3, r.named("/Auto/Step").size());
        assertEquals(3, r.named("/Shot/Mode").size());
        assertEquals("CAMERA", r.named("/Shot/Mode").get(1).asString());
    }

    @Test public void maxHzLimitsWritesButKeepsTheLatest() throws Exception {
        MatchLog log = open();
        MatchLog.Number n = log.number("/Vision/RangeIn", "in", Policy.maxHz(10));
        long end = System.nanoTime() + 350_000_000L;
        int calls = 0;
        while (System.nanoTime() < end) {
            n.set(calls++);
            Thread.sleep(1);
        }
        assertEquals(calls - 1, n.get(), 0);
        log.close();
        int written = read(log).named("/Vision/RangeIn").size();
        assertTrue("written " + written + " of " + calls, written >= 3 && written <= 5);
    }

    @Test public void posesAreWpilibPose2dStructsInMeters() throws Exception {
        MatchLog log = open();
        MatchLog.Pose p = log.pose("/Odometry/Robot");
        log.pose("/Auto/Target");                       // the schema is written once
        p.setInches(100, 50, Math.PI);
        log.close();
        WpiLogTestReader r = read(log);
        WpiLogTestReader.Record rec = r.only("/Odometry/Robot");
        assertEquals("struct:Pose2d", rec.entry.type);
        assertEquals(2.54, rec.asDouble(0), 1e-12);
        assertEquals(1.27, rec.asDouble(1), 1e-12);
        assertEquals(Math.PI, rec.asDouble(2), 0);
        assertEquals("Translation2d translation;Rotation2d rotation", r.only("/.schema/struct:Pose2d").asString());
        assertEquals("double x;double y", r.only("/.schema/struct:Translation2d").asString());
        assertEquals("double value", r.only("/.schema/struct:Rotation2d").asString());
    }

    @Test public void poseArraysArePose2dStructsBackToBackWrittenWhenTheyChange() throws Exception {
        MatchLog log = open();
        log.pose("/Odometry/Robot");
        MatchLog.Poses path = log.poses("/Auto/Path");                    // the schemas are still written once
        assertEquals("struct:Pose2d[]", path.type());
        assertEquals("on change", path.policy().toString());
        double[] x = {100, 0, 7}, y = {50, -10, 7}, h = {Math.PI, 0.25, 7};
        path.setInches(x, y, h, 2);                                      // the first 2 only
        x[0] = 999;                                                      // the caller may reuse its arrays:
        double[] latest = new double[6];
        assertEquals(2, path.copyLatest(latest));
        assertEquals(2.54, latest[0], 1e-12);                            // the log kept its own copy
        x[0] = 100;
        path.setInches(x, y, h, 2);                                      // same contents: not written
        assertEquals(2, path.count());
        x[1] = 1;
        path.setInches(x, y, h, 2);
        path.set(x, y, h, 99);                                           // count beyond the arrays: all 3
        path.set(null, y, h, 2);                                         // nothing
        double[] copy = new double[6];
        assertEquals(0, path.copyLatest(copy));
        log.close();
        WpiLogTestReader r = read(log);
        List<WpiLogTestReader.Record> rec = r.named("/Auto/Path");
        assertEquals("struct:Pose2d[]", rec.get(0).entry.type);
        assertEquals("{\"unit\":\"m\",\"policy\":\"on change\"}", rec.get(0).entry.metadata);
        assertEquals(4, rec.size());
        assertEquals(48, rec.get(0).payload.length);
        assertEquals(2.54, rec.get(0).asDouble(0), 1e-12);
        assertEquals(1.27, rec.get(0).asDouble(1), 1e-12);
        assertEquals(Math.PI, rec.get(0).asDouble(2), 0);
        assertEquals(0, rec.get(0).asDouble(3), 0);
        assertEquals(-0.254, rec.get(0).asDouble(4), 1e-12);
        assertEquals(0.25, rec.get(0).asDouble(5), 0);
        assertEquals(0.0254, rec.get(1).asDouble(3), 1e-12);
        assertEquals(72, rec.get(2).payload.length);
        assertEquals(7, rec.get(2).asDouble(8), 0);                      // set() takes meters as they are
        assertEquals(0, rec.get(3).payload.length);
        assertEquals(1, r.named("/.schema/struct:Pose2d").size());
    }

    @Test public void poseArraysCanBeWrittenEveryLoop() throws Exception {
        MatchLog log = open();
        MatchLog.Poses seen = log.poses("/Vision/Seen", Policy.EVERY_LOOP);
        double[] v = {1};
        for (int i = 0; i < 5; i++) seen.set(v, v, v, 1);
        double[] copy = new double[3];
        assertEquals(1, seen.copyLatest(copy));
        assertEquals("1.0;1.0;1.0", seen.latestText());
        log.close();
        assertEquals(5, read(log).named("/Vision/Seen").size());
    }

    @Test public void tunablesAreReadOnlyUntilAllowedAndEveryChangeIsLogged() throws Exception {
        MatchLog log = open();
        final double[] p = {0.2};
        MatchLog.Tunable t = log.tunable("/Shooter/P", "", 0, 1, () -> p[0], v -> p[0] = v);
        assertEquals(MatchLog.Tunable.NUMBER, t.kind());
        assertEquals(0.2, t.initial(), 0);
        assertEquals(MatchLog.Tunable.Result.READONLY, t.apply(0.5));
        log.allowTuning(true);
        assertEquals(MatchLog.Tunable.Result.OUT_OF_RANGE, t.apply(1.5));
        assertEquals(MatchLog.Tunable.Result.OUT_OF_RANGE, t.apply(Double.NaN));
        assertEquals(MatchLog.Tunable.Result.OK, t.apply(0.5));
        assertEquals(0.5, p[0], 0);
        assertEquals(0.2, t.initial(), 0);                              // the declared value stays
        p[0] = 0.7;                                     // the code changed it itself
        t.sync();
        t.sync();
        log.close();
        WpiLogTestReader r = read(log);
        List<WpiLogTestReader.Record> values = r.named("/Shooter/P");
        assertEquals(3, values.size());                 // start, apply, sync
        assertEquals(0.2, values.get(0).asDouble(), 0);
        assertEquals(0.5, values.get(1).asDouble(), 0);
        assertEquals(0.7, values.get(2).asDouble(), 0);
        List<WpiLogTestReader.Record> events = r.named(MatchLog.EVENTS);
        assertEquals("Tune: /Shooter/P = 0.5 (was 0.2)", events.get(0).asString());
        assertTrue(events.get(events.size() - 1).asString().endsWith("; /Shooter/P = 0.7"));
    }

    @Test public void formatPrintsNumbersWithoutFloatNoise() {
        assertEquals("0.05", MatchLog.format(0.0500030517578125));           // the Hub's 16.16: 3277/65536
        assertEquals("12.2", MatchLog.format(12.199996948242188));           // 799539/65536
        assertEquals("0.05", MatchLog.format(0.05f));                        // a float: 0.05000000074505806
        assertEquals("2.95", MatchLog.format(2.95f));
        assertEquals("12.2", MatchLog.format(12.2f));
        assertEquals("4500", MatchLog.format(4500.0));                       // whole numbers: no ".0"
        assertEquals("-3", MatchLog.format(-3.0));
        assertEquals("0", MatchLog.format(0.0));
        assertEquals("0", MatchLog.format(-0.0));
        assertEquals("NaN", MatchLog.format(Double.NaN));
        assertEquals("Infinity", MatchLog.format(Double.POSITIVE_INFINITY));
        assertEquals("-Infinity", MatchLog.format(Double.NEGATIVE_INFINITY));
        assertEquals("0.012", MatchLog.format(0.012));                       // a plain double: shortest round trip
        assertEquals("1.00146", MatchLog.format(1.00146));
        assertEquals("1.001460123", MatchLog.format(1.001460123));           // real digits stay
        assertEquals("-0.25", MatchLog.format(-0.25));
        assertEquals("0.3333333333333333", MatchLog.format(1.0 / 3));
        assertEquals("0.30000000000000004", MatchLog.format(0.1 + 0.2));     // a double's own rounding is kept
        assertEquals("0.0000123", MatchLog.format(0.0000123));               // plain, not 1.23E-5
        assertEquals("0.00001526", MatchLog.format(0x1p-16));                // on the grid but tiny: not 0.00002
        assertEquals("1.5E-8", MatchLog.format(1.5e-8));
        assertEquals("123456789.123", MatchLog.format(123456789.123));
        assertEquals("100000000000000000000", MatchLog.format(1e20));
        for (double v : new double[] {0.012, 1.0 / 3, 0.1 + 0.2, 1.001460123, 1.5e-8, Math.PI, -1e-300, Double.MAX_VALUE}) {
            assertEquals(v, Double.parseDouble(MatchLog.format(v)), 0);      // plain doubles round-trip exactly
        }
    }

    @Test public void tuneEventsAndTheStopSummaryUseFormat() throws Exception {
        MatchLog log = open();
        final double[] f = {12.199996948242188}, rpm = {4400}, kp = {0.05f};
        MatchLog.Tunable tf = log.tunable("/Shooter/F", "", 0, 100, () -> f[0], v -> f[0] = v);
        MatchLog.Tunable tr = log.tunable("/Shooter/Rpm", "rpm", 0, 6000, () -> rpm[0], v -> rpm[0] = v);
        log.tunable("/Shooter/P", "", 0, 1, () -> kp[0], v -> kp[0] = v);
        log.allowTuning(true);
        assertEquals(MatchLog.Tunable.Result.OK, tf.apply(12.5));
        assertEquals(MatchLog.Tunable.Result.OK, tr.apply(4500));
        f[0] = 0.0500030517578125;
        log.close();
        List<WpiLogTestReader.Record> events = read(log).named(MatchLog.EVENTS);
        assertEquals("Tune: /Shooter/F = 12.5 (was 12.2)", events.get(0).asString());
        assertEquals("Tune: /Shooter/Rpm = 4500 (was 4400)", events.get(1).asString());
        String stop = events.get(events.size() - 1).asString();
        assertTrue(stop, stop.endsWith("; /Shooter/F = 0.05; /Shooter/Rpm = 4500; /Shooter/P = 0.05"));
    }

    @Test public void closeWritesThePhaseTotalsAndAStopEvent() throws Exception {
        MatchLog log = open();
        MatchLog.Number n = log.number("/x", "");
        for (int i = 0; i < 100; i++) n.set(i);
        log.event("Support", "pose reset");
        log.close();
        log.close();                                    // twice is fine
        n.set(1);                                       // after close: ignored, not counted as dropped
        assertFalse(log.isOpen());
        WpiLogTestReader r = read(log);
        List<WpiLogTestReader.Record> phase = r.named(MatchLog.PHASE);
        assertEquals("INIT", phase.get(0).asString());
        assertEquals("STOP", phase.get(phase.size() - 1).asString());
        long values = r.only("/Logger/Values").asLong();
        assertTrue("values " + values, values >= 100);
        assertEquals(0, r.only("/Logger/Dropped").asLong());
        assertEquals(0, log.dropped());
        List<WpiLogTestReader.Record> events = r.named(MatchLog.EVENTS);
        assertEquals("Support: pose reset", events.get(0).asString());
        assertTrue(events.get(1).asString().startsWith("STOP: "));
        assertEquals(100, r.named("/x").size());
    }

    @Test public void declaringANameTwiceReturnsTheSameChannelOrFailsOnAnotherType() {
        MatchLog log = open();
        MatchLog.Number a = log.number("/x", "deg");
        assertSame(a, log.number("/x", "deg"));
        try {
            log.flag("/x");
            fail("expected a type clash");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("/x"));
        }
        log.close();
    }

    @Test public void decimalsIsADisplayHintInTheChannelsMetadata() throws Exception {
        MatchLog log = open();
        MatchLog.Number yaw = log.number("/Init/Pinpoint/YawScalar", "").decimals(6);
        MatchLog.Number plain = log.number("/Turret/TargetDeg", "deg");
        MatchLog.Pose pose = log.pose("/Odometry/Robot").decimals(3);
        MatchLog.Poses path = log.poses("/Auto/Path").decimals(2);
        final double[] p = {0.2};
        MatchLog.Tunable t = log.tunable("/Shooter/P", "", 0, 1, () -> p[0], v -> p[0] = v).decimals(4);
        MatchLog.Command c = log.command("/Lab/Beat", "", 0, 10, v -> {}).decimals(0);
        MatchLog.Number wide = log.number("/Wide", "").decimals(99);       // clamped, never throws
        assertSame(yaw, log.number("/Init/Pinpoint/YawScalar", ""));
        assertEquals(6, yaw.decimals());
        assertEquals(-1, plain.decimals());
        assertEquals(MatchLog.Channel.MAX_DECIMALS, wide.decimals());
        assertEquals(0, log.number("/Narrow", "").decimals(-3).decimals());
        yaw.set(1.00146);
        pose.set(1, 2, 3);
        log.close();
        WpiLogTestReader r = read(log);
        assertEquals("{\"unit\":\"\",\"policy\":\"every loop\",\"decimals\":6}",
                r.entries.get("/Init/Pinpoint/YawScalar").metadata);
        assertEquals("{\"unit\":\"deg\",\"policy\":\"every loop\"}", r.entries.get("/Turret/TargetDeg").metadata);
        assertEquals(3, new JSONObject(r.entries.get("/Odometry/Robot").metadata).getInt("decimals"));
        assertEquals(2, new JSONObject(r.entries.get("/Auto/Path").metadata).getInt("decimals"));
        assertEquals(4, new JSONObject(r.entries.get("/Shooter/P").metadata).getInt("decimals"));
        assertEquals(0, new JSONObject(r.entries.get("/Lab/Beat").metadata).getInt("decimals"));
        assertEquals("max 1 Hz", new JSONObject(r.entries.get("/Lab/Beat").metadata).getString("policy"));
        assertEquals(1.00146, r.only("/Init/Pinpoint/YawScalar").asDouble(), 0);   // the value is kept in full
        assertEquals(4, t.decimals());
        assertEquals(0, c.decimals());
    }

    /** Whether the part of the file saved so far has started {@code name}. */
    private static boolean saved(MatchLog log, String name) {
        try {
            return read(log).entries.containsKey(name);
        } catch (Exception notYet) {
            return false;                                                  // nothing saved yet
        }
    }

    @Test public void decimalsSetAfterTheStartWasWrittenFollowsAsASetMetadataRecord() throws Exception {
        MatchLog log = open();
        MatchLog.Number n = log.number("/Late", "in");
        n.set(1);
        long until = System.nanoTime() + 2_000_000_000L;
        while (!saved(log, "/Late") && System.nanoTime() < until) Thread.sleep(20);   // saved every 250 ms
        assertTrue(saved(log, "/Late"));
        n.decimals(2);
        n.decimals(2);                                                     // the same again: nothing more
        log.close();
        WpiLogTestReader.Entry e = read(log).entries.get("/Late");
        assertEquals("{\"unit\":\"in\",\"policy\":\"every loop\",\"decimals\":2}", e.metadata);
        assertEquals(1, e.metadataChanges);
    }

    @Test public void channelsAreListedInOrderWithTheirGroup() {
        MatchLog log = open();
        log.number("/Turret/TargetDeg", "deg");
        log.flag("/Shot/Ready");
        List<MatchLog.Channel> c = log.channels();
        assertEquals(MatchLog.PHASE, c.get(0).name());
        assertEquals("Turret", c.get(1).group());
        assertEquals("/Shot/Ready (boolean, on change)", c.get(2).toString());
        log.close();
    }

    @TeleOp(name = "Qual2 TeleOp") static final class NamedTeleOp {}
    @Autonomous(name = "Park Auto 1") static final class NamedAuto {}
    @TeleOp static final class Unnamed {}

    @Test public void opModeNamesComeFromTheAnnotations() {
        assertEquals("Qual2 TeleOp", MatchLog.nameFromAnnotations(NamedTeleOp.class));
        assertEquals("Park Auto 1", MatchLog.nameFromAnnotations(NamedAuto.class));
        assertEquals("Unnamed", MatchLog.nameFromAnnotations(Unnamed.class));
        assertEquals("Park_Auto_1", MatchLog.safeFileName("Park Auto 1"));
        assertEquals("a_b", MatchLog.safeFileName("a/:b"));
        assertEquals("OpMode", MatchLog.safeFileName(" "));
    }

    @Test public void runInfoJsonEscapes() throws Exception {
        String json = RunInfo.of("BL\"UE", "x\\y").with("note", "a\nb").toJson();
        JSONObject o = new JSONObject(json);
        assertEquals("BL\"UE", o.getString("alliance"));
        assertEquals("x\\y", o.getString("build"));
        assertEquals("a\nb", o.getString("note"));
    }

    @Test public void aTunableWhoseGetterThrowsDoesNotStopTheLogClosing() throws Exception {
        MatchLog log = open();
        final boolean[] broken = {false};
        log.tunable("/Shooter/P", "", 0, 1, () -> {
            if (broken[0]) throw new IllegalStateException("motor gone");
            return 0.2;
        }, v -> {});
        broken[0] = true;
        log.close();                                    // must not throw into robot code
        assertFalse(log.isOpen());
        List<WpiLogTestReader.Record> events = read(log).named(MatchLog.EVENTS);
        String stop = events.get(events.size() - 1).asString();
        assertTrue(stop, stop.startsWith("STOP: ") && stop.contains("/Shooter/P = unreadable"));
    }
}
