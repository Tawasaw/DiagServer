package com.eclipse30618.ftc.diaglib.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.qualcomm.robotcore.eventloop.opmode.LinearOpMode;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** What the log does off the robot loop (on its writer thread): command timeouts and the SDK's warnings and errors. */
public final class MatchLogOffLoopTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** The SDK status a test sets. */
    private static final class FakeSdk implements MatchLog.SdkStatus {
        volatile String warning, error;
        volatile RuntimeException fail;

        @Override public String warning() {
            if (fail != null) throw fail;
            return warning;
        }

        @Override public String error() {
            return error;
        }
    }

    private final FakeSdk sdk = new FakeSdk();

    @After public void tearDown() {
        MatchLog.sdk = MatchLog.ROBOT_LOG;
    }

    private MatchLog open() {
        MatchLog.sdk = sdk;
        return MatchLog.open(tmp.getRoot(), "Lab", RunInfo.of("RED", "b42"));
    }

    private static List<String> events(WpiLogTestReader r) {
        List<String> out = new ArrayList<>();
        for (WpiLogTestReader.Record e : r.named(MatchLog.EVENTS)) if (!e.asString().startsWith("STOP: ")) out.add(e.asString());
        return out;
    }

    private static List<String> texts(WpiLogTestReader r, String name) {
        List<String> out = new ArrayList<>();
        for (WpiLogTestReader.Record e : r.named(name)) out.add(e.asString());
        return out;
    }

    // ---- Commands -----------------------------------------------------------------------------------------

    @Test public void aCommandLogsStartedStoppedAndItsValueAtMostOnceASecond() throws Exception {
        MatchLog log = open();
        final double[] seen = {-1};
        final int[] tunes = {0};
        log.listen(new MatchLog.Listener() {
            @Override public void onEvent(MatchLog l, long micros, String text) {}
            @Override public void onTune(MatchLog l, MatchLog.Tunable t, double v) { tunes[0]++; }
            @Override public void onPhase(MatchLog l, String phase) {}
        });
        MatchLog.Command beat = log.command("/Lab/Heartbeat", "", 0, 1e9, v -> seen[0] = v);
        assertEquals(MatchLog.Tunable.COMMAND, beat.kind());
        assertTrue(Double.isNaN(beat.initial()));
        assertFalse(beat.hasValue());
        assertEquals(MatchLog.Tunable.Result.READONLY, beat.apply(1));
        log.allowTuning(true);
        assertEquals(MatchLog.Tunable.Result.OUT_OF_RANGE, beat.apply(-1));
        assertFalse(beat.active());

        for (int i = 0; i < 100; i++) assertEquals(MatchLog.Tunable.Result.OK, beat.apply(i));
        assertEquals(99, seen[0], 0);
        assertEquals(99, beat.get(), 0);
        assertTrue(beat.active());
        log.housekeeping(System.nanoTime());                              // not quiet yet
        assertTrue(beat.active());
        log.housekeeping(System.nanoTime() + MatchLog.Command.QUIET_NS + 1); // a quiet second: stopped
        assertFalse(beat.active());

        beat.apply(500);                                                  // starts again
        assertTrue(beat.active());
        log.close();                                                      // ends it
        assertFalse(beat.active());
        assertEquals(0, tunes[0]);

        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        List<WpiLogTestReader.Record> values = r.named("/Lab/Heartbeat");
        assertEquals("{\"unit\":\"\",\"policy\":\"max 1 Hz\"}", values.get(0).entry.metadata);
        assertEquals(3, values.size());                                   // the first, the last before "stopped", 500
        assertEquals(0, values.get(0).asDouble(), 0);
        assertEquals(99, values.get(1).asDouble(), 0);
        assertEquals(500, values.get(2).asDouble(), 0);
        List<String> ev = events(r);
        assertEquals("[Command /Lab/Heartbeat: started, Command /Lab/Heartbeat: stopped, "
                + "Command /Lab/Heartbeat: started, Command /Lab/Heartbeat: stopped]", ev.toString());
        String stop = r.named(MatchLog.EVENTS).get(r.named(MatchLog.EVENTS).size() - 1).asString();
        assertTrue(stop, stop.startsWith("STOP: ") && !stop.contains("Heartbeat"));
    }

    @Test public void theWriterThreadNoticesAQuietCommandByItself() throws Exception {
        MatchLog log = open();
        log.allowTuning(true);
        MatchLog.Command beat = log.command("/Lab/Heartbeat", "", 0, 10, v -> { });
        beat.apply(1);
        long end = System.nanoTime() + 3_000_000_000L;
        while (beat.active() && System.nanoTime() < end) Thread.sleep(20);
        assertFalse(beat.active());
        log.close();
    }

    @Test public void aCommandAndATunableCannotShareAName() {
        MatchLog log = open();
        log.command("/Lab/X", "", 0, 1, v -> { });
        try {
            log.tunable("/Lab/X", "", 0, 1, () -> 0, v -> { });
            org.junit.Assert.fail("expected a type clash");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Command"));
        } finally {
            log.close();
        }
    }

    // ---- SDK warnings and errors ------------------------------------------------------------------------

    @Test public void sdkWarningsAndErrorsBecomeEventsAndTextChannels() throws Exception {
        MatchLog log = open();
        log.pollSdk();                                                    // all clear: nothing declared
        for (MatchLog.Channel c : log.channels()) assertFalse(c.name().startsWith("/Robot/Sdk"));

        sdk.warning = "Battery low (11.2 V)";
        log.pollSdk();
        log.pollSdk();                                                    // unchanged: nothing more
        sdk.warning = "  Battery low (11.2 V) ";                          // the same once trimmed
        log.pollSdk();
        sdk.error = "Hub 2 is not responding";
        log.pollSdk();
        sdk.warning = null;                                               // cleared
        sdk.error = "";
        log.pollSdk();
        sdk.fail = new IllegalStateException("busy");                     // a failing SDK call is skipped
        log.pollSdk();
        sdk.fail = null;
        sdk.warning = "Pinpoint I2C";
        log.pollSdk();
        log.close();

        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        assertEquals("[SDK warning: Battery low (11.2 V), SDK error: Hub 2 is not responding, SDK warning cleared, "
                + "SDK warning: Pinpoint I2C]", events(r).toString());
        assertEquals("[Battery low (11.2 V), , Pinpoint I2C]", texts(r, MatchLog.SDK_WARNING).toString());
        assertEquals("[Hub 2 is not responding, ]", texts(r, MatchLog.SDK_ERROR).toString());
        assertEquals("string", r.entries.get(MatchLog.SDK_ERROR).type);
    }

    @Test public void theWriterThreadPollsTheSdkByItself() throws Exception {
        sdk.warning = "already there";
        MatchLog log = open();
        long end = System.nanoTime() + 3_000_000_000L;
        boolean seen = false;
        while (!seen && System.nanoTime() < end) {
            Thread.sleep(20);
            for (MatchLog.Channel c : log.channels()) seen |= c.name().equals(MatchLog.SDK_WARNING);
        }
        log.close();
        assertTrue(seen);
        assertEquals("[SDK warning: already there]", events(new WpiLogTestReader(log.file().toPath())).toString());
    }

    @Test public void withoutTheSdkPollingStopsQuietly() throws Exception {
        MatchLog.sdk = new MatchLog.SdkStatus() {
            @Override public String warning() { throw new NoClassDefFoundError("android/util/Log"); }
            @Override public String error() { return ""; }
        };
        MatchLog log = MatchLog.open(tmp.getRoot(), "Lab", RunInfo.of("RED", "b42"));
        log.pollSdk();
        log.pollSdk();
        log.close();
        assertNull(log.error());
        assertEquals("[]", events(new WpiLogTestReader(log.file().toPath())).toString());
    }

    @Test public void theRealSdkCallsNeverThrowOnAHost() {
        MatchLog log = MatchLog.open(tmp.getRoot(), "Lab", RunInfo.of("RED", "b42"));   // MatchLog.ROBOT_LOG
        log.pollSdk();
        log.close();
    }

    // ---- OpMode crashes ---------------------------------------------------------------------------------

    static final class Crashing extends LinearOpMode {
        @Override public void runOpMode() {}
    }

    @Test public void anOpModesUncaughtExceptionIsReadAsTheDriverStationShowsIt() throws Exception {
        Crashing op = new Crashing();
        assertNull(MatchLog.crash(op));
        java.lang.reflect.Field f = Class.forName("com.qualcomm.robotcore.eventloop.opmode.OpModeInternal")
                .getDeclaredField("exception");
        f.setAccessible(true);
        f.set(op, new IllegalStateException("arm motor missing"));
        assertEquals("User code threw an uncaught exception: java.lang.IllegalStateException: arm motor missing",
                MatchLog.crash(op));
        assertNull(MatchLog.crash("not an OpMode"));
        assertNull(MatchLog.crash(null));
    }
}
