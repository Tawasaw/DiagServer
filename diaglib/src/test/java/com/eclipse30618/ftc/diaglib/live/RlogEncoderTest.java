package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The RLOG bytes ({@link RlogEncoder}), read back with {@link RlogTestDecoder} (AdvantageScope's decoder
 * ported) and, for the smallest messages, compared byte for byte with what AdvantageKit's RLOGEncoder writes.
 */
public final class RlogEncoderTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private MatchLog log;
    private double shooterP = 0.01;

    @After public void tearDown() {
        if (log != null) log.close();
    }

    private MatchLog open(RunInfo info) {
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", info);
        return log;
    }

    /** A log with one channel of each kind, all set, a tunable, and one channel never set. */
    private MatchLog openFull() {
        open(RunInfo.of("RED", "b42").with(MatchLog.MODE, "TELEOP"));
        log.number("/Turret/AngleDeg", "deg").set(41.5);
        log.flag("/Shot/Ready").set(true);
        log.integer("/Auto/Step", "").set(-3);
        log.text("/Shot/Mode").set("NEAR é");
        log.pose("/Odometry/Robot").setInches(48, 24, 1.5);
        log.tunable("/Shooter/P", "", 0, 1, () -> shooterP, v -> shooterP = v);
        log.number("/Unset/X", "");
        return log;
    }

    private long at(double seconds) {
        return log.startNanos() + Math.round(seconds * 1e9);
    }

    private static RlogTestDecoder decode(byte[]... frameBodies) {
        RlogTestDecoder d = new RlogTestDecoder();
        for (byte[] body : frameBodies) d.feed(RlogEncoder.frame(body));
        assertEquals(0, d.leftover());
        return d;
    }

    @Test public void aNewcomerGetsTheRevisionEveryKeyWithItsTypeAndEveryValue() {
        openFull();
        RlogEncoder e = new RlogEncoder(log);
        long before = System.currentTimeMillis() * 1000;
        e.cycle(at(2.5));
        long after = System.currentTimeMillis() * 1000;
        RlogTestDecoder d = decode(e.newcomer());

        assertEquals(Integer.valueOf(2), d.revision);
        assertEquals(Arrays.asList(2.5), d.cycles);                       // the log's clock, in seconds
        assertEquals("double", d.typesByKey.get("/Turret/AngleDeg"));
        assertEquals("boolean", d.typesByKey.get("/Shot/Ready"));
        assertEquals("int64", d.typesByKey.get("/Auto/Step"));
        assertEquals("string", d.typesByKey.get("/Shot/Mode"));
        assertEquals("struct:Pose2d", d.typesByKey.get("/Odometry/Robot"));
        assertEquals("double", d.typesByKey.get("/Shooter/P"));
        assertEquals("structschema", d.typesByKey.get("/.schema/struct:Pose2d"));
        assertFalse(d.typesByKey.containsKey(MatchLog.EVENTS));           // defined with the first event
        assertFalse(d.typesByKey.containsKey("/Unset/X"));                // no value, no key (as AdvantageKit)

        assertEquals(41.5, (Double) d.lastValue("/Turret/AngleDeg"), 0);
        assertEquals(true, d.lastValue("/Shot/Ready"));
        assertEquals(-3L, d.lastValue("/Auto/Step"));
        assertEquals("NEAR é", d.lastValue("/Shot/Mode"));
        assertArrayEquals(new double[] {48 * 0.0254, 24 * 0.0254, 1.5}, RlogTestDecoder.pose(d.lastValue("/Odometry/Robot")), 0);
        assertEquals(0.01, (Double) d.lastValue("/Shooter/P"), 0);
        assertEquals("INIT", d.lastValue(MatchLog.PHASE));
        assertNull(d.last(MatchLog.EVENTS));                               // no old event is repeated

        Map<String, String> schemas = new LinkedHashMap<>();
        schemas.put("Translation2d", "double x;double y");
        schemas.put("Rotation2d", "double value");
        schemas.put("Pose2d", "Translation2d translation;Rotation2d rotation");
        assertEquals(schemas, d.schemas);                                 // nested types first, as in the file
        assertTrue(d.idOf("/.schema/struct:Pose2d") < d.idOf("/Odometry/Robot"));

        // The file's run information and AdvantageKit's keys.
        assertEquals("Qual2 TeleOp", d.lastValue("/Metadata/opMode"));
        assertEquals("RED", d.lastValue("/Metadata/alliance"));
        assertEquals("b42", d.lastValue("/Metadata/build"));
        assertEquals(false, d.lastValue(MatchLog.ENABLED));
        assertEquals(false, d.lastValue(MatchLog.AUTONOMOUS));
        assertEquals(1L, d.lastValue(MatchLog.ALLIANCE_STATION));
        long epoch = (Long) d.lastValue(MatchLog.EPOCH_TIME);
        assertTrue(epoch >= before && epoch <= after);
        assertEquals("int64", d.typesByKey.get(MatchLog.EPOCH_TIME));
    }

    @Test public void poseArraysAreStructPose2dArraysWithTheSchemas() {
        open(RunInfo.of("RED", "b"));
        MatchLog.Poses path = log.poses("/Auto/Path");
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        assertFalse(d.typesByKey.containsKey("/Auto/Path"));               // no value yet
        assertEquals("Translation2d translation;Rotation2d rotation", d.schemas.get("Pose2d"));   // sent with the channel

        double[] xs = new double[40], ys = new double[40], hs = new double[40];
        for (int i = 0; i < 40; i++) {
            xs[i] = i;
            ys[i] = -i;
            hs[i] = i / 10.0;
        }
        path.setInches(xs, ys, hs, 20);                                   // more than the encoder's first buffer
        d.feed(RlogEncoder.frame(e.cycle(at(1.02))));
        assertEquals("struct:Pose2d[]", d.typesByKey.get("/Auto/Path"));
        assertTrue(d.idOf("/.schema/struct:Pose2d") < d.idOf("/Auto/Path"));
        byte[] raw = (byte[]) d.lastValue("/Auto/Path");
        assertEquals(20 * 24, raw.length);
        ByteBuffer b = ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 20; i++) {
            assertEquals(i * 0.0254, b.getDouble(24 * i), 1e-12);
            assertEquals(-i * 0.0254, b.getDouble(24 * i + 8), 1e-12);
            assertEquals(i / 10.0, b.getDouble(24 * i + 16), 0);
        }

        int before = d.of("/Auto/Path").size();
        path.setInches(xs, ys, hs, 20);                                   // same contents: not sent again
        d.feed(RlogEncoder.frame(e.cycle(at(1.04))));
        assertEquals(before, d.of("/Auto/Path").size());
        path.set(null, null, null, 0);                                    // empty is a value of length 0
        d.feed(RlogEncoder.frame(e.cycle(at(1.06))));
        assertEquals(0, ((byte[]) d.lastValue("/Auto/Path")).length);
    }

    @Test public void aPoseArrayLongerThanRlogAllowsIsCutToWholePoses() {
        open(RunInfo.of("RED", "b"));
        int n = RlogEncoder.MAX_POSES + 10;
        log.poses("/Vision/Seen").set(new double[n], new double[n], new double[n], n);
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        assertEquals(24 * RlogEncoder.MAX_POSES, ((byte[]) d.lastValue("/Vision/Seen")).length);
    }

    @Test public void aCommandHasNoValueUntilItsFirstSet() {
        open(RunInfo.of("RED", "b"));
        MatchLog.Command c = log.command("/Lab/Heartbeat", "", 0, 100, v -> { });
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        assertFalse(d.typesByKey.containsKey("/Lab/Heartbeat"));
        log.allowTuning(true);
        assertEquals(MatchLog.Tunable.Result.OK, c.apply(7));
        d.feed(RlogEncoder.frame(e.cycle(at(1.02))));
        assertEquals("double", d.typesByKey.get("/Lab/Heartbeat"));
        assertEquals(7.0, (Double) d.lastValue("/Lab/Heartbeat"), 0);
    }

    @Test public void unknownModeAndAllianceAreLeftOutAsInTheFile() {
        open(RunInfo.of("purple", "b"));
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        assertFalse(d.typesByKey.containsKey(MatchLog.AUTONOMOUS));
        assertFalse(d.typesByKey.containsKey(MatchLog.ALLIANCE_STATION));
        assertTrue(d.typesByKey.containsKey(MatchLog.ENABLED));
        assertTrue(d.schemas.isEmpty());                                 // no pose, no schemas
    }

    @Test public void aCycleCarriesOnlyWhatChangedByteForByte() {
        openFull();
        MatchLog.Number angle = (MatchLog.Number) log.channels().get(1);
        assertEquals("/Turret/AngleDeg", angle.name());
        RlogEncoder e = new RlogEncoder(log);
        byte[] first = e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        assertTrue(first.length > 100);

        byte[] quiet = e.cycle(at(1.02));                                  // nothing changed: the timestamp only
        assertArrayEquals(timestamp(1.02), quiet);

        angle.set(42.25);
        int id = d.idOf("/Turret/AngleDeg");
        ByteArrayOutputStream want = new ByteArrayOutputStream();
        want.write(timestamp(1.04), 0, 9);
        want.write(2);                                                    // field
        want.write(id >> 8);
        want.write(id);
        want.write(0);                                                    // length 8
        want.write(8);
        want.write(ByteBuffer.allocate(8).putDouble(42.25).array(), 0, 8); // big-endian
        byte[] changed = e.cycle(at(1.04));
        assertArrayEquals(want.toByteArray(), changed);

        d.feed(RlogEncoder.frame(quiet));
        d.feed(RlogEncoder.frame(changed));
        assertEquals(Arrays.asList(1.0, 1.02, 1.04), d.cycles);
        assertEquals(42.25, (Double) d.lastValue("/Turret/AngleDeg"), 0);
        assertEquals(1.04, d.last("/Turret/AngleDeg").timestamp, 0);
    }

    @Test public void aChannelDeclaredLaterIsDefinedInTheCycleWhereItFirstHasAValue() {
        open(RunInfo.of("RED", "b"));
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        MatchLog.Number late = log.number("/Late/V", "");
        byte[] notYet = e.cycle(at(1.2));                                 // (within the second: no epoch time)
        assertArrayEquals(timestamp(1.2), notYet);                        // declared, no value: nothing
        late.set(-0.5);
        int id = d.keyIds.size();                                         // the next key ID
        ByteArrayOutputStream want = new ByteArrayOutputStream();
        want.write(timestamp(1.4), 0, 9);
        want.write(1);                                                    // key: id, key, type
        want.write(id >> 8);
        want.write(id);
        want.write(0);
        want.write(7);
        want.write("/Late/V".getBytes(StandardCharsets.UTF_8), 0, 7);
        want.write(0);
        want.write(6);
        want.write("double".getBytes(StandardCharsets.UTF_8), 0, 6);
        want.write(2);                                                    // field
        want.write(id >> 8);
        want.write(id);
        want.write(0);
        want.write(8);
        want.write(ByteBuffer.allocate(8).putDouble(-0.5).array(), 0, 8);
        byte[] defined = e.cycle(at(1.4));
        assertArrayEquals(want.toByteArray(), defined);
        d.feed(RlogEncoder.frame(notYet));
        d.feed(RlogEncoder.frame(defined));
        assertEquals(-0.5, (Double) d.lastValue("/Late/V"), 0);
    }

    @Test public void phasesAndEnabledFollowTheLog() {
        openFull();
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        log.phase("RUN");
        d.feed(RlogEncoder.frame(e.cycle(at(2))));
        assertEquals("RUN", d.lastValue(MatchLog.PHASE));
        assertEquals(true, d.lastValue(MatchLog.ENABLED));
        assertEquals(2.0, d.last(MatchLog.ENABLED).timestamp, 0);
        log.phase("ENDGAME");
        d.feed(RlogEncoder.frame(e.cycle(at(3))));
        assertEquals("ENDGAME", d.lastValue(MatchLog.PHASE));
        assertEquals(2, d.of(MatchLog.ENABLED).size());                    // still enabled: not sent again
        log.close();
        d.feed(RlogEncoder.frame(e.cycle(at(4))));                        // the values stay readable after close
        assertEquals("STOP", d.lastValue(MatchLog.PHASE));
        assertEquals(false, d.lastValue(MatchLog.ENABLED));
    }

    @Test public void eventsAreCyclesAtTheirOwnTimesBeforeTheSample() {
        openFull();
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        e.event(1_234_567, "Support: pose reset");
        e.event(1_300_000, "START");
        assertTrue(e.hasEvents());
        d.feed(RlogEncoder.frame(e.cycle(at(1.5))));
        assertFalse(e.hasEvents());
        List<RlogTestDecoder.Value> events = d.of(MatchLog.EVENTS);
        assertEquals(2, events.size());
        assertEquals("Support: pose reset", events.get(0).value);
        assertEquals(1.234567, events.get(0).timestamp, 0);
        assertEquals("START", events.get(1).value);
        assertEquals(1.3, events.get(1).timestamp, 0);
        assertEquals(Arrays.asList(1.0, 1.234567, 1.3, 1.5), d.cycles);

        RlogTestDecoder late = decode(e.newcomer());                      // a later client: no old events
        assertNull(late.last(MatchLog.EVENTS));
        assertEquals("string", late.typesByKey.get(MatchLog.EVENTS));

        for (int i = 0; i < RlogEncoder.MAX_EVENTS + 5; i++) e.event(2_000_000 + i, "Spam " + i);
        assertEquals(5, e.eventsDropped());
        e.discardEvents();
        assertFalse(e.hasEvents());
    }

    @Test public void aResyncBringsBackAClientThatMissedCyclesAndKeys() {
        openFull();
        MatchLog.Number angle = (MatchLog.Number) log.channels().get(1);
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        angle.set(7);
        e.cycle(at(2));                                                   // missed
        log.flag("/Late/Flag").set(true);
        e.cycle(at(3));                                                   // missed, with a new key
        angle.set(8);
        e.cycle(at(4));
        d.feed(RlogEncoder.frame(e.resync()));
        assertEquals(8.0, (Double) d.lastValue("/Turret/AngleDeg"), 0);
        assertEquals(true, d.lastValue("/Late/Flag"));
        assertEquals(4.0, d.last("/Late/Flag").timestamp, 0);
        assertEquals(Integer.valueOf(2), d.revision);                    // no second revision byte
    }

    @Test public void longTextIsCutAtACharacterBoundary() {
        open(RunInfo.of("RED", "b"));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 20000; i++) b.append('é');                     // 40000 bytes of UTF-8
        log.text("/Long/Text").set(b.toString());
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        String got = (String) d.lastValue("/Long/Text");
        assertEquals(RlogEncoder.MAX_BYTES / 2, got.length());             // 16383 whole characters
        assertTrue(got.getBytes(StandardCharsets.UTF_8).length <= Short.MAX_VALUE);
        assertEquals(b.substring(0, got.length()), got);
    }

    @Test public void aFailingTunableGetterIsLeftOutNotThrown() {
        open(RunInfo.of("RED", "b"));
        final boolean[] fail = {false};
        log.tunable("/Bad/P", "", 0, 1, () -> {
            if (fail[0]) throw new IllegalStateException("broken");
            return 0.5;
        }, v -> {});
        fail[0] = true;
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        RlogTestDecoder d = decode(e.newcomer());
        assertNull(d.last("/Bad/P"));
        assertEquals("INIT", d.lastValue(MatchLog.PHASE));
        fail[0] = false;                                                  // MatchLog.close() reads it too
    }

    @Test public void framesAreLengthPrefixedAndEmptyOnesAreKeepalives() {
        assertArrayEquals(new byte[] {0, 0, 0, 3, 7, 8, 9}, RlogEncoder.frame(new byte[] {7, 8, 9}));
        RlogTestDecoder d = new RlogTestDecoder();
        open(RunInfo.of("RED", "b"));
        RlogEncoder e = new RlogEncoder(log);
        e.cycle(at(1));
        byte[] stream = concat(RlogEncoder.frame(new byte[0]), RlogEncoder.frame(e.newcomer()), RlogEncoder.frame(new byte[0]));
        for (int i = 0; i < stream.length; i += 5) d.feed(Arrays.copyOfRange(stream, i, Math.min(stream.length, i + 5)));
        assertEquals(1, d.frames);
        assertEquals(2, d.emptyFrames);
        assertEquals(0, d.leftover());
        assertEquals("INIT", d.lastValue(MatchLog.PHASE));
    }

    private static byte[] timestamp(double seconds) {
        return ByteBuffer.allocate(9).put((byte) 0).putDouble(seconds).array();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
}
