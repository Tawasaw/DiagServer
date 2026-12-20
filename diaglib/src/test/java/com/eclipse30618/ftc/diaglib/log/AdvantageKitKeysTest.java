package com.eclipse30618.ftc.diaglib.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.qualcomm.robotcore.eventloop.opmode.Autonomous;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
import java.util.List;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The AdvantageKit keys AdvantageScope reads: enabled, autonomous, alliance station, wall-clock time. */
public final class AdvantageKitKeysTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private WpiLogTestReader run(RunInfo info, String... phases) throws Exception {
        MatchLog log = MatchLog.open(tmp.getRoot(), "T", info);
        for (String p : phases) log.phase(p);
        log.close();
        assertNull(log.error());
        return new WpiLogTestReader(log.file().toPath());
    }

    private static String booleans(List<WpiLogTestReader.Record> records) {
        StringBuilder b = new StringBuilder();
        for (WpiLogTestReader.Record r : records) b.append(r.asBoolean() ? 'T' : 'F');
        return b.toString();
    }

    @Test public void enabledIsFalseInInitTrueFromRunAndFalseAtStop() throws Exception {
        WpiLogTestReader r = run(RunInfo.of("RED", "b"), "RUN", "ENDGAME", "RUN");
        List<WpiLogTestReader.Record> enabled = r.named(MatchLog.ENABLED);
        assertEquals("FTF", booleans(enabled));                           // ENDGAME and RUN again: still enabled
        assertEquals("boolean", enabled.get(0).entry.type);
        List<WpiLogTestReader.Record> phase = r.named(MatchLog.PHASE);
        assertEquals("RUN", phase.get(1).asString());
        assertTrue(enabled.get(1).time >= phase.get(1).time);
        assertEquals(phase.get(phase.size() - 1).time, enabled.get(2).time, 100_000);
    }

    @Test public void neverStartedStaysDisabled() throws Exception {
        assertEquals("F", booleans(run(RunInfo.of("RED", "b")).named(MatchLog.ENABLED)));
    }

    @Test public void autonomousComesFromTheRunInfoModeOrIsLeftOut() throws Exception {
        assertTrue(run(RunInfo.of("RED", "b").with(MatchLog.MODE, "AUTONOMOUS")).only(MatchLog.AUTONOMOUS).asBoolean());
        assertFalse(run(RunInfo.of("RED", "b").with(MatchLog.MODE, "teleop")).only(MatchLog.AUTONOMOUS).asBoolean());
        assertTrue(run(RunInfo.of("RED", "b")).named(MatchLog.AUTONOMOUS).isEmpty());
        assertTrue(run(RunInfo.of("RED", "b").with(MatchLog.MODE, "practice")).named(MatchLog.AUTONOMOUS).isEmpty());
    }

    @Autonomous(name = "Park Auto 1") static final class AnAuto {}
    @TeleOp(name = "Qual2 TeleOp") static final class ATeleOp {}
    static final class Neither {}

    @Test public void theOpModeKindIsDetectedFromItsAnnotations() {
        assertEquals("AUTONOMOUS", MatchLog.modeFromAnnotations(AnAuto.class));
        assertEquals("TELEOP", MatchLog.modeFromAnnotations(ATeleOp.class));
        assertNull(MatchLog.modeFromAnnotations(Neither.class));
        assertNull(MatchLog.mode(null, null));
        assertEquals(Boolean.TRUE, MatchLog.autonomous("Auto"));
        assertEquals(Boolean.FALSE, MatchLog.autonomous(" TELE "));
        assertNull(MatchLog.autonomous(null));
    }

    @Test public void aGivenModeWinsAndIsInTheHeader() throws Exception {
        WpiLogTestReader r = run(RunInfo.of("BLUE", "b").with(MatchLog.MODE, "TELEOP"));
        assertEquals("TELEOP", new JSONObject(r.header).getString(MatchLog.MODE));
        assertEquals("TELEOP", r.only("/Metadata/mode").asString());
    }

    @Test public void allianceStationsAsAdvantageScopeNumbersThem() throws Exception {
        assertEquals(1, MatchLog.allianceStation("RED"));
        assertEquals(4, MatchLog.allianceStation("blue"));
        assertEquals(2, MatchLog.allianceStation("Red2"));
        assertEquals(3, MatchLog.allianceStation("red 3"));
        assertEquals(6, MatchLog.allianceStation("BLUE_3"));
        assertEquals(5, MatchLog.allianceStation(" Blue-2 "));
        assertEquals(0, MatchLog.allianceStation(""));
        assertEquals(0, MatchLog.allianceStation("GREEN"));
        assertEquals(0, MatchLog.allianceStation("Red4"));
        assertEquals(0, MatchLog.allianceStation(null));

        WpiLogTestReader blue = run(RunInfo.of("Blue2", "b"));
        WpiLogTestReader.Record station = blue.only(MatchLog.ALLIANCE_STATION);
        assertEquals("int64", station.entry.type);
        assertEquals(5, station.asLong());
        assertTrue(run(RunInfo.of("", "b")).named(MatchLog.ALLIANCE_STATION).isEmpty());
        assertTrue(run(null).named(MatchLog.ALLIANCE_STATION).isEmpty());
    }

    @Test public void wallClockTimeAtOpenAndAboutOnceASecond() throws Exception {
        long before = System.currentTimeMillis() * 1000;
        MatchLog log = MatchLog.open(tmp.getRoot(), "T", RunInfo.of("RED", "b"));
        Thread.sleep(2300);
        log.close();
        long after = System.currentTimeMillis() * 1000;
        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        List<WpiLogTestReader.Record> epoch = r.named(MatchLog.EPOCH_TIME);
        assertEquals("int64", epoch.get(0).entry.type);
        assertEquals("{\"unit\":\"us\",\"policy\":\"max 1 Hz\"}", epoch.get(0).entry.metadata);
        assertTrue("records " + epoch.size(), epoch.size() >= 2 && epoch.size() <= 4);   // at open, then ~1/s
        long last = 0, lastTime = -1;
        for (WpiLogTestReader.Record e : epoch) {
            assertTrue(e.asLong() >= before && e.asLong() <= after);
            assertTrue(e.asLong() >= last);
            assertTrue(e.time > lastTime);
            // The wall clock and the log clock agree to within a few milliseconds.
            assertEquals(e.asLong() - before, e.time, 50_000);
            last = e.asLong();
            lastTime = e.time;
        }
        assertEquals(0, r.only("/Logger/Dropped").asLong());
    }

    @Test public void theKeysAreNotLiveChannels() {
        MatchLog log = MatchLog.open(tmp.getRoot(), "T", RunInfo.of("RED", "b").with(MatchLog.MODE, "TELEOP"));
        try {
            assertEquals(1, log.channels().size());                         // only /Robot/Phase
            assertEquals(MatchLog.PHASE, log.channels().get(0).name());
        } finally {
            log.close();
        }
    }
}
