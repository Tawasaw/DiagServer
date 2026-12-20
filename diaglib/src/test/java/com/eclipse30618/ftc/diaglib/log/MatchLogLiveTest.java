package com.eclipse30618.ftc.diaglib.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** What the live server needs from MatchLog: the listener, the current log, the clock, the run information. */
public final class MatchLogLiveTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @After public void tearDown() {
        MatchLog.watch(null);
    }

    private MatchLog open(String name) {
        return MatchLog.open(tmp.getRoot(), name, RunInfo.of("RED", "b42"));
    }

    private static class Recorder implements MatchLog.Listener, MatchLog.Watcher {
        final List<String> seen = new ArrayList<>();

        @Override public synchronized void onEvent(MatchLog log, long micros, String text) { seen.add("event " + text); }
        @Override public synchronized void onTune(MatchLog log, MatchLog.Tunable t, double v) { seen.add("tune " + t.name() + "=" + v); }
        @Override public synchronized void onPhase(MatchLog log, String phase) { seen.add("phase " + phase); }
        @Override public synchronized void attached(MatchLog log) { seen.add("attached " + log.opModeName()); }
        @Override public synchronized void detached(MatchLog log) { seen.add("detached " + log.opModeName()); }
    }

    @Test public void theListenerHearsEventsTunesAndPhaseChanges() {
        MatchLog log = open("T");
        final double[] p = {0.2};
        Recorder r = new Recorder();
        log.listen(r);
        MatchLog.Tunable t = log.tunable("/A/P", "", 0, 1, () -> p[0], v -> p[0] = v);   // declaring: no tune
        log.event("Support", "hello");
        log.phase("RUN");
        log.phase("RUN");
        log.allowTuning(true);
        t.apply(0.5);
        t.sync();                                                         // unchanged: nothing
        p[0] = 0.7;
        t.sync();
        log.close();
        assertEquals("event Support: hello", r.seen.get(0));
        assertEquals("phase RUN", r.seen.get(1));
        assertEquals("tune /A/P=0.5", r.seen.get(2));
        assertEquals("event Tune: /A/P = 0.5 (was 0.2)", r.seen.get(3));
        assertEquals("tune /A/P=0.7", r.seen.get(4));
        assertEquals("phase STOP", r.seen.get(5));
        assertTrue(r.seen.get(6).startsWith("event STOP: "));
        assertEquals(7, r.seen.size());
        log.event("After", "close");                                      // closed: nothing more
        assertEquals(7, r.seen.size());
    }

    @Test public void aFailingListenerNeverBreaksLogging() throws Exception {
        MatchLog log = open("T");
        log.listen(new MatchLog.Listener() {
            @Override public void onEvent(MatchLog l, long micros, String text) { throw new IllegalStateException(); }
            @Override public void onTune(MatchLog l, MatchLog.Tunable t, double v) { throw new IllegalStateException(); }
            @Override public void onPhase(MatchLog l, String phase) { throw new IllegalStateException(); }
        });
        log.event("Support", "still logged");
        log.phase("RUN");
        log.close();
        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        assertEquals("Support: still logged", r.named(MatchLog.EVENTS).get(0).asString());
        assertNull(log.error());
    }

    @Test public void eventTimesAreOnTheFilesClock() throws Exception {
        MatchLog log = open("T");
        final long[] at = new long[1];
        log.listen(new Recorder() {
            @Override public synchronized void onEvent(MatchLog l, long micros, String text) { if (at[0] == 0) at[0] = micros; }
        });
        Thread.sleep(5);
        log.event("Tick", "");
        log.close();
        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        assertEquals(r.named(MatchLog.EVENTS).get(0).time, at[0]);
        assertTrue(at[0] >= 5000);
        assertEquals(0, log.micros(log.startNanos()));
        assertEquals(1500, log.micros(log.startNanos() + 1_500_000));
        assertEquals(0, log.micros(log.startNanos() - 10));
    }

    @Test public void theLatestOpenLogIsCurrentAndTheWatcherIsTold() {
        Recorder w = new Recorder();
        MatchLog.watch(w);
        MatchLog a = open("A");
        assertSame(a, MatchLog.current());
        MatchLog b = open("B");
        assertSame(b, MatchLog.current());
        a.close();                                                        // not current: b stays
        assertSame(b, MatchLog.current());
        b.close();
        assertNull(MatchLog.current());
        assertEquals("[attached A, attached B, detached A, detached B]", w.seen.toString());
        MatchLog.watch(null);
        open("C").close();
        assertEquals(4, w.seen.size());
    }

    @Test public void aFileIsRecordingUntilItsLogCloses() {
        MatchLog log = open("T");
        assertTrue(MatchLog.isRecording(log.file()));
        assertTrue(MatchLog.isRecording(log.file().getAbsoluteFile()));
        log.close();
        assertFalse(MatchLog.isRecording(log.file()));
        assertFalse(MatchLog.isRecording(null));
    }

    @Test public void runInfoAndPhaseForTheDescription() {
        MatchLog log = MatchLog.open(tmp.getRoot(), "Qual2 Auto", RunInfo.of("BLUE", "b7").with("git", "abc"));
        RunInfo info = log.info();
        assertEquals("Qual2 Auto", info.get("opMode"));
        assertEquals("BLUE", info.get("alliance"));
        assertEquals("b7", info.get("build"));
        assertEquals("abc", info.get("git"));
        assertEquals(MatchLog.VERSION, info.get("diaglib"));
        assertTrue(info.get("started").matches("\\d{4}-\\d\\d-\\d\\dT.*"));
        info.with("alliance", "changed");                                 // a copy
        assertEquals("BLUE", log.info().get("alliance"));
        assertEquals("INIT", log.phaseName());
        log.phase("RUN");
        assertEquals("RUN", log.phaseName());
        log.close();
        assertEquals("STOP", log.phaseName());
    }

    @Test public void aClosedLogRefusesTuning() {
        MatchLog log = open("T");
        final double[] p = {0.2};
        MatchLog.Tunable t = log.tunable("/A/P", "", 0, 1, () -> p[0], v -> p[0] = v);
        log.allowTuning(true);
        log.close();
        assertEquals(MatchLog.Tunable.Result.READONLY, t.apply(0.5));
        assertEquals(0.2, p[0], 0);
    }
}
