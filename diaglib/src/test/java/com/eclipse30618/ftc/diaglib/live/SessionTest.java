package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.Policy;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import com.eclipse30618.ftc.diaglib.log.WpiLogTestReader;
import java.io.File;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Every protocol-3 message and error, without sockets (docs/protocol.md). */
public final class SessionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private LiveHub hub;
    private Fake a;
    private MatchLog log;
    private double shooterP;

    @Before public void setUp() {
        hub = new LiveHub(100);
        hub.start(true);
        a = new Fake(hub, tmp.getRoot());
    }

    @After public void tearDown() {
        hub.stop();
        if (log != null) log.close();
    }

    private MatchLog open() {
        log = MatchLog.open(tmp.getRoot(), "Qual2 TeleOp", RunInfo.of("RED", "b42")
                .with("mode", "TELEOP").with("robot.name", "Helios").with("robot.aheadIn", "6.61"));
        return log;
    }

    private static JSONObject describe(String line) throws Exception {
        assertTrue(line, line.startsWith("DESCRIBE {"));
        return new JSONObject(line.substring("DESCRIBE ".length()));
    }

    /** Opens a log with one channel of each kind and a tunable, and lets the hub describe it. */
    private long openFull() {
        open();
        log.number("/Turret/AngleDeg", "deg");
        log.flag("/Shot/Ready");
        log.integer("/Auto/Step", "");
        log.text("/Shot/Mode");
        log.pose("/Odometry/Robot");
        shooterP = 0.01;
        log.tunable("/Shooter/P", "", 0, 1, () -> shooterP, v -> shooterP = v);
        return Fake.settle(hub, log.startNanos() + 1_000_000);
    }

    // ---- HOWDY / DESCRIBE --------------------------------------------------------------------------------

    @Test public void howdyBeforeAnyLogDescribesNoRun() throws Exception {
        JSONObject d = describe(a.reply("HOWDY"));
        assertEquals(3, d.getInt("protocol_version"));
        assertEquals(MatchLog.VERSION, d.getString("diaglib"));
        assertEquals(1, d.getInt("revision"));
        assertEquals(100, d.getInt("max_rate_hz"));
        assertTrue(d.isNull("run"));
        assertEquals(0, d.getJSONArray("channels").length());
        assertEquals(0, d.getJSONArray("tunables").length());
        assertEquals(0, d.getJSONArray("cameras").length());
    }

    @Test public void describeListsTheRunChannelsAndTunablesInOrder() throws Exception {
        openFull();
        String line = a.reply("howdy");                             // commands are case-insensitive
        JSONObject d = describe(line);
        assertEquals(2, d.getInt("revision"));
        JSONObject run = d.getJSONObject("run");
        assertEquals("Qual2 TeleOp", run.getString("opMode"));
        assertEquals("RED", run.getString("alliance"));
        assertEquals("b42", run.getString("build"));
        assertEquals("INIT", run.getString("phase"));
        assertEquals(log.info().get("started"), run.getString("started"));
        assertEquals(log.file().getName(), run.getString("file"));
        assertEquals("TELEOP", run.getString("mode"));                 // for live Auto/TeleOp shading
        assertEquals("Helios", run.getString("robot.name"));          // the rest of the run information
        assertEquals("6.61", run.getString("robot.aheadIn"));         // e.g. the robot outline

        JSONArray ch = d.getJSONArray("channels");
        String[] names = {"/Robot/Phase", "/Turret/AngleDeg", "/Shot/Ready", "/Auto/Step", "/Shot/Mode", "/Odometry/Robot", "/Shooter/P"};
        String[] types = {"string", "double", "boolean", "int64", "string", "struct:Pose2d", "double"};
        assertEquals(log.channels().size(), ch.length());
        for (int i = 0; i < names.length; i++) {
            assertEquals(names[i], ch.getJSONObject(i).getString("name"));
            assertEquals(types[i], ch.getJSONObject(i).getString("type"));
        }
        JSONObject turret = ch.getJSONObject(1);
        assertEquals("deg", turret.getString("unit"));
        assertEquals("Turret", turret.getString("group"));
        assertEquals("every loop", turret.getString("policy"));
        assertEquals("on change", ch.getJSONObject(2).getString("policy"));
        assertEquals("m", ch.getJSONObject(5).getString("unit"));
        assertTrue(line, line.contains("{\"name\":\"/Turret/AngleDeg\",\"type\":\"double\",\"unit\":\"deg\",\"group\":\"Turret\",\"policy\":\"every loop\"}"));
        assertTrue(line, line.contains("\"run\":{\"opMode\":\"Qual2 TeleOp\",\"alliance\":\"RED\",\"build\":\"b42\",\"phase\":\"INIT\",\"started\":\""));

        JSONArray tun = d.getJSONArray("tunables");
        assertEquals(1, tun.length());
        JSONObject p = tun.getJSONObject(0);
        assertTrue(line, line.contains("\"tunables\":[{\"name\":\"/Shooter/P\",\"kind\":\"number\",\"type\":\"double\",\"unit\":\"\",\"min\":0,\"max\":1,\"initial\":0.01,\"value\":0.01,\"readonly\":false}]"));
        assertEquals("/Shooter/P", p.getString("name"));
        assertEquals(0, p.getDouble("min"), 0);
        assertEquals(1, p.getDouble("max"), 0);
        assertEquals(0.01, p.getDouble("value"), 0);
        assertEquals(0.01, p.getDouble("initial"), 0);
        assertEquals("number", p.getString("kind"));
        assertFalse(p.getBoolean("readonly"));
    }

    @Test public void describeGivesDecimalsOnlyForChannelsThatSetThem() throws Exception {
        open();
        log.number("/Init/Pinpoint/YawScalar", "").decimals(6);
        log.number("/Turret/AngleDeg", "deg");
        log.pose("/Odometry/Robot").decimals(3);
        Fake.settle(hub, log.startNanos() + 1_000_000);
        String line = a.reply("HOWDY");
        assertTrue(line, line.contains("{\"name\":\"/Init/Pinpoint/YawScalar\",\"type\":\"double\",\"unit\":\"\",\"group\":\"Init\",\"policy\":\"every loop\",\"decimals\":6}"));
        JSONArray ch = describe(line).getJSONArray("channels");
        assertEquals(6, ch.getJSONObject(1).getInt("decimals"));
        assertFalse(ch.getJSONObject(2).has("decimals"));
        assertEquals(3, ch.getJSONObject(3).getInt("decimals"));
        assertFalse(ch.getJSONObject(0).has("decimals"));
    }

    @Test public void initialStaysTheDeclaredValueWhileValueFollowsChanges() throws Exception {
        openFull();
        assertEquals("OK", a.reply("SET /Shooter/P=0.5"));
        JSONObject p = describe(a.reply("HOWDY")).getJSONArray("tunables").getJSONObject(0);
        assertEquals(0.01, p.getDouble("initial"), 0);
        assertEquals(0.5, p.getDouble("value"), 0);
    }

    @Test public void describeKeysComeInTheDocumentedOrder() throws Exception {
        String line = a.reply("HOWDY");
        assertTrue(line, line.startsWith("DESCRIBE {\"protocol_version\":3,\"diaglib\":"));
        assertTrue(line, line.contains(",\"revision\":1,\"max_rate_hz\":100,\"run\":null,\"channels\":[],\"tunables\":[],\"cameras\":[]}"));
    }

    @Test public void describeEscapesJsonAndHasNoRawNewlines() throws Exception {
        open();
        String weird = "/Odd/\"quoted\" back\\slash\nnew\tline\u0001é✓";
        log.number(weird, "°/s");
        log.tunable("/Odd/Unbounded", "", Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, () -> Double.NaN, v -> { });
        Fake.settle(hub, log.startNanos());
        String line = a.reply("HOWDY");
        assertFalse(line.contains("\n"));
        assertFalse(line.contains("\u0001"));
        assertTrue(line.contains("\\u0001"));
        JSONObject d = describe(line);
        assertEquals(weird, d.getJSONArray("channels").getJSONObject(1).getString("name"));
        assertEquals("°/s", d.getJSONArray("channels").getJSONObject(1).getString("unit"));
        JSONObject t = d.getJSONArray("tunables").getJSONObject(0);
        assertTrue(t.isNull("min"));
        assertTrue(t.isNull("max"));
        assertTrue(t.isNull("value"));
    }

    @Test public void describeIsPushedOnceWhenAttachedChannelsSettle() throws Exception {
        a.reply("HOWDY");
        a.drain();
        open();
        long t = log.startNanos();
        hub.tick(t);
        log.number("/A/One", "");
        hub.tick(t + 50_000_000L);                                    // still changing: wait
        log.number("/A/Two", "");
        hub.tick(t + 120_000_000L);
        assertTrue(a.starting("DESCRIBE").isEmpty());
        hub.tick(t + 230_000_000L);                                   // unchanged for 100 ms: describe
        List<String> d = a.starting("DESCRIBE");
        assertEquals(1, d.size());
        JSONObject j = describe(d.get(0));
        assertEquals(2, j.getInt("revision"));
        assertEquals(3, j.getJSONArray("channels").length());
        hub.tick(t + 400_000_000L);
        assertEquals(1, a.starting("DESCRIBE").size());               // nothing new: no push
    }

    @Test public void aChannelListThatKeepsChangingIsDescribedWithinHalfASecond() throws Exception {
        a.reply("HOWDY");
        open();
        long t = log.startNanos();
        for (int i = 0; i <= 10; i++) {
            log.number("/Busy/N" + i, "");
            hub.tick(t + i * 60_000_000L);
        }
        assertEquals(2, a.starting("DESCRIBE").size());               // the reply, then one push by 500 ms
    }

    @Test public void describePushesOnlyGoToClientsThatSaidHowdy() {
        Fake quiet = new Fake(hub, tmp.getRoot());
        a.reply("HOWDY");
        openFull();
        assertEquals(2, a.starting("DESCRIBE").size());
        assertTrue(quiet.lines.isEmpty());
    }

    @Test public void closingTheLogSendsStopThenDescribesNoRun() throws Exception {
        long t = openFull();
        a.reply("HOWDY");
        a.drain();
        log.close();
        hub.tick(t + 1);
        List<String> out = a.drain();
        assertEquals("RUN {\"opMode\":\"Qual2 TeleOp\",\"phase\":\"STOP\"}", out.get(0));
        assertTrue(out.get(1), out.get(1).startsWith("EVENT ") && out.get(1).contains(" STOP: "));
        JSONObject d = describe(out.get(2));
        assertEquals(3, d.getInt("revision"));
        assertTrue(d.isNull("run"));
        assertEquals(0, d.getJSONArray("channels").length());
        assertEquals(3, out.size());
    }

    @Test public void camerasAreListedWhileRunning() throws Exception {
        Object cam = new Object();
        a.reply("HOWDY");
        try {
            LiveCameras.add(cam, "limelight", 5800, 5802);
            Fake.settle(hub, 0);
            JSONObject d = describe(a.last());
            assertEquals(2, d.getInt("revision"));
            JSONObject c = d.getJSONArray("cameras").getJSONObject(0);
            assertEquals("limelight", c.getString("kind"));
            assertEquals(5800, c.getInt("preview_port"));
            assertEquals(5802, c.getInt("record_port"));
        } finally {
            LiveCameras.remove(cam);
        }
        Fake.settle(hub, 1_000_000_000L);
        assertEquals(0, describe(a.last()).getJSONArray("cameras").length());
    }

    // ---- SUB / DATA --------------------------------------------------------------------------------------

    @Test public void subAllSendsTheTimeThenEveryChannelsLatestValue() {
        long t = openFull();
        assertEquals("OK", a.reply("SUB ALL rate=50"));
        hub.tick(t + 1);
        assertEquals("DATA " + log.micros(t + 1) + ",INIT,,,,,,0.01", a.last());   // nothing set yet

        ((MatchLog.Number) find("/Turret/AngleDeg")).set(41.5);
        ((MatchLog.Flag) find("/Shot/Ready")).set(true);
        ((MatchLog.Int) find("/Auto/Step")).set(-3);
        ((MatchLog.Text) find("/Shot/Mode")).set("a,b\nc\rd");
        ((MatchLog.Pose) find("/Odometry/Robot")).set(1.25, -0.5, 3.0);
        hub.tick(t + 30_000_000L);
        assertEquals("DATA " + log.micros(t + 30_000_000L) + ",INIT,41.5,true,-3,a;b c d,1.25;-0.5;3.0,0.01", a.last());
    }

    @Test public void dataFieldsAlwaysMatchTheColumns() {
        long t = openFull();
        ((MatchLog.Text) find("/Shot/Mode")).set(",,,");
        a.reply("SUB ALL");
        hub.tick(t + 1);
        assertEquals(1 + log.channels().size(), a.last().substring(5).split(",", -1).length);
    }

    @Test public void subListKeepsItsOrderAndUnknownNamesAreEmpty() {
        long t = openFull();
        ((MatchLog.Number) find("/Turret/AngleDeg")).set(2);
        assertEquals("OK", a.reply("SUB /Shooter/P, /Nope/Missing ,/Turret/AngleDeg rate=10"));
        hub.tick(t + 1);
        assertEquals("DATA " + log.micros(t + 1) + ",0.01,,2.0", a.last());
    }

    @Test public void dataFollowsTheRateAndTheRateIsCapped() {
        long t = openFull();
        a.reply("SUB ALL rate=10");
        int before = a.starting("DATA").size();
        for (long ms = 1; ms <= 1000; ms += 5) hub.tick(t + ms * 1_000_000L);
        assertEquals(10, a.starting("DATA").size() - before, 1);

        a.reply("SUB ALL rate=1000");                                    // above max_rate_hz (100)
        before = a.starting("DATA").size();
        long start = t + 2_000_000_000L;
        for (long ms = 0; ms < 1000; ms += 5) hub.tick(start + ms * 1_000_000L);
        assertEquals(100, a.starting("DATA").size() - before, 1);
    }

    @Test public void defaultRateIsTwenty() {
        long t = openFull();
        a.reply("SUB ALL");
        int before = a.starting("DATA").size();
        for (long ms = 1; ms <= 1000; ms += 5) hub.tick(t + ms * 1_000_000L);
        assertEquals(20, a.starting("DATA").size() - before, 1);
    }

    @Test public void subNoneStopsData() {
        long t = openFull();
        a.reply("SUB ALL rate=100");
        hub.tick(t + 1);
        assertEquals("OK", a.reply("SUB NONE"));
        int before = a.starting("DATA").size();
        for (long ms = 1; ms <= 200; ms += 5) hub.tick(t + 1 + ms * 1_000_000L);
        assertEquals(before, a.starting("DATA").size());
    }

    @Test public void noDataWithoutALog() {
        assertEquals("OK", a.reply("SUB ALL rate=100"));
        for (long ms = 0; ms <= 100; ms += 5) hub.tick(ms * 1_000_000L);
        assertTrue(a.starting("DATA").isEmpty());
    }

    @Test public void aSubscriptionCarriesOverToTheNextOpMode() {
        long t = openFull();
        a.reply("SUB /Turret/AngleDeg,/Robot/Phase rate=100");
        log.close();
        hub.tick(t + 1);
        MatchLog second = MatchLog.open(tmp.getRoot(), "Qual2 Auto", RunInfo.of("BLUE", "b43"));
        try {
            second.number("/Turret/AngleDeg", "deg").set(7);
            long t2 = Fake.settle(hub, second.startNanos());
            hub.tick(t2 + 20_000_000L);
            assertEquals("DATA " + second.micros(t2 + 20_000_000L) + ",7.0,INIT", a.last());
        } finally {
            second.close();
        }
    }

    @Test public void subErrors() {
        openFull();
        for (String bad : Arrays.asList("SUB", "SUB rate=5", "SUB ALL rate=0", "SUB ALL rate=abc", "SUB ALL rate=2.5",
                "SUB ALL rate=-1", "SUB ALL rate=99999999999", "SUB a,,b", "SUB a, ,b", "SUB rate=5 ALL", "SUB ,a")) {
            String r = a.reply(bad);
            assertTrue(bad + " -> " + r, r.startsWith("ERR invalid"));
        }
    }

    // ---- SET -------------------------------------------------------------------------------------------

    @Test public void setAppliesLogsAndTellsEveryClientAfterTheOk() throws Exception {
        long t = openFull();
        Fake b = new Fake(hub, tmp.getRoot());
        Fake quiet = new Fake(hub, tmp.getRoot());
        a.reply("HOWDY");
        b.reply("HOWDY");
        a.drain();
        b.drain();
        assertEquals("OK", a.reply("SET /Shooter/P = 0.012"));
        assertEquals(0.012, shooterP, 0);
        hub.tick(t + 1);
        for (Fake f : Arrays.asList(a, b)) {
            List<String> out = f.drain();
            if (f == a) assertEquals("OK", out.remove(0));
            assertEquals("TUNE /Shooter/P=0.012", out.get(0));
            assertTrue(out.get(1), out.get(1).matches("EVENT \\d+ Tune: /Shooter/P = 0\\.012 \\(was 0\\.01\\)"));
            assertEquals(2, out.size());
        }
        assertTrue(quiet.lines.isEmpty());

        log.close();
        WpiLogTestReader r = new WpiLogTestReader(log.file().toPath());
        List<WpiLogTestReader.Record> values = r.named("/Shooter/P");
        assertEquals(0.012, values.get(values.size() - 1).asDouble(), 0);
        assertEquals("Tune: /Shooter/P = 0.012 (was 0.01)", r.named(MatchLog.EVENTS).get(0).asString());
    }

    @Test public void setErrors() {
        openFull();
        for (String bad : Arrays.asList("SET", "SET /Shooter/P", "SET =1", "SET /Shooter/P=", "SET /Shooter/P=abc",
                "SET /Shooter/P=NaN", "SET /Shooter/P=Infinity", "SET /Shooter/P=0x10", "SET /Shooter/P=1f",
                "SET /Shooter/P=1e999", "SET /Shooter/P=1 2")) {
            String r = a.reply(bad);
            assertTrue(bad + " -> " + r, r.startsWith("ERR invalid"));
        }
        assertEquals("ERR unknown /Shooter/Q", a.reply("SET /Shooter/Q=1"));
        assertEquals("ERR unknown /Turret/AngleDeg", a.reply("SET /Turret/AngleDeg=1"));   // a channel, not a tunable
        assertEquals("ERR range /Shooter/P must be within [0.0, 1.0]", a.reply("SET /Shooter/P=7"));
        assertEquals("ERR range /Shooter/P must be within [0.0, 1.0]", a.reply("SET /Shooter/P=-0.5"));
        assertEquals("OK", a.reply("SET /Shooter/P=1"));                 // limits are inclusive
        assertEquals("OK", a.reply("SET /Shooter/P=+.5e0"));
        assertEquals(0.5, shooterP, 0);
    }

    @Test public void setIsReadonlyWhenTuningIsOff() throws Exception {
        long t = openFull();
        hub.stop();                                                       // the server switching off
        assertEquals("ERR readonly tuning is off", a.reply("SET /Shooter/P=0.5"));
        assertEquals(0.01, shooterP, 0);
    }

    @Test public void readonlyIsDescribed() throws Exception {
        LiveHub off = new LiveHub(100);
        Fake c = new Fake(off, tmp.getRoot());
        off.attached(open());                                            // attached with tuning off
        Fake.settle(off, log.startNanos());
        log.tunable("/Shooter/D", "", 0, 1, () -> 0, v -> { });
        Fake.settle(off, log.startNanos() + 1_000_000_000L);
        JSONObject d = describe(c.reply("HOWDY"));
        assertTrue(d.getJSONArray("tunables").getJSONObject(0).getBoolean("readonly"));
        assertEquals("ERR readonly tuning is off", c.reply("SET /Shooter/D=0.5"));
        off.stop();
    }

    @Test public void setWithoutALogIsUnknown() {
        assertEquals("ERR unknown /Shooter/P", a.reply("SET /Shooter/P=0.5"));
    }

    @Test public void aChangeMadeByTheCodeIsPushedAsTune() {
        long t = openFull();
        a.reply("HOWDY");
        a.drain();
        shooterP = 0.3;
        ((MatchLog.Tunable) find("/Shooter/P")).sync();
        ((MatchLog.Tunable) find("/Shooter/P")).sync();                   // unchanged: nothing
        hub.tick(t + 1);
        assertEquals(Arrays.asList("TUNE /Shooter/P=0.3"), a.drain());
    }

    // ---- Commands ----------------------------------------------------------------------------------------

    private volatile double beat = -1;

    private long openWithCommand() {
        openFull();
        log.command("/Lab/Heartbeat", "s", 0, 1000, v -> beat = v);
        return Fake.settle(hub, log.startNanos() + 2_000_000);
    }

    @Test public void aCommandIsATunableOfKindCommandWithNoValueYet() throws Exception {
        openWithCommand();
        String line = a.reply("HOWDY");
        JSONObject d = describe(line);
        JSONArray tun = d.getJSONArray("tunables");
        assertEquals(2, tun.length());
        JSONObject c = tun.getJSONObject(1);
        assertEquals("/Lab/Heartbeat", c.getString("name"));
        assertEquals("command", c.getString("kind"));
        assertEquals("double", c.getString("type"));
        assertEquals("s", c.getString("unit"));
        assertTrue(c.isNull("initial"));
        assertTrue(c.isNull("value"));
        assertFalse(c.getBoolean("readonly"));
        assertTrue(line, line.contains("{\"name\":\"/Lab/Heartbeat\",\"kind\":\"command\",\"type\":\"double\",\"unit\":\"s\",\"min\":0,\"max\":1000,\"initial\":null,\"value\":null,\"readonly\":false}"));
        JSONArray ch = d.getJSONArray("channels");
        JSONObject channel = ch.getJSONObject(ch.length() - 1);
        assertEquals("/Lab/Heartbeat", channel.getString("name"));
        assertEquals("max 1 Hz", channel.getString("policy"));
    }

    @Test public void setOnACommandRunsTheSetterButIsNeitherTunedNorPushed() throws Exception {
        long t = openWithCommand();
        Fake b = new Fake(hub, tmp.getRoot());
        a.reply("HOWDY");
        b.reply("HOWDY");
        a.drain();
        b.drain();
        for (int i = 1; i <= 5; i++) assertEquals("OK", a.reply("SET /Lab/Heartbeat=" + i));
        assertEquals(5, beat, 0);
        hub.tick(t + 1);
        List<String> out = a.drain();
        for (int i = 0; i < 5; i++) assertEquals("OK", out.remove(0));
        assertEquals(out.toString(), 1, out.size());                      // only "started", once
        assertTrue(out.get(0), out.get(0).matches("EVENT \\d+ Command /Lab/Heartbeat: started"));
        List<String> other = b.drain();
        assertEquals(other.toString(), 1, other.size());
        assertTrue(other.get(0).endsWith("Command /Lab/Heartbeat: started"));
        assertEquals(5, ((MatchLog.Tunable) find("/Lab/Heartbeat")).get(), 0);
    }

    @Test public void aCommandAnswersLikeATunable() {
        long t = openWithCommand();
        assertEquals("ERR range /Lab/Heartbeat must be within [0.0, 1000.0]", a.reply("SET /Lab/Heartbeat=1001"));
        assertEquals("ERR invalid not a number: x", a.reply("SET /Lab/Heartbeat=x"));
        assertEquals(-1, beat, 0);
        a.reply("SUB /Lab/Heartbeat rate=50");
        hub.tick(t + 1);
        assertEquals("DATA " + log.micros(t + 1) + ",", a.last());          // no value yet
        assertEquals("OK", a.reply("SET /Lab/Heartbeat=12.5"));
        hub.tick(t + 40_000_000L);
        assertEquals("DATA " + log.micros(t + 40_000_000L) + ",12.5", a.last());
        hub.stop();
        assertEquals("ERR readonly tuning is off", a.reply("SET /Lab/Heartbeat=3"));
        assertEquals(12.5, beat, 0);
    }

    // ---- Pose arrays ------------------------------------------------------------------------------------

    @Test public void poseArraysAreDescribedAndSentAsPosesSeparatedByBars() throws Exception {
        open();
        MatchLog.Pose one = log.pose("/Odometry/Robot");
        MatchLog.Poses path = log.poses("/Auto/Path");
        long t = Fake.settle(hub, log.startNanos() + 1_000_000);
        JSONObject c = describe(a.reply("HOWDY")).getJSONArray("channels").getJSONObject(2);
        assertEquals("/Auto/Path", c.getString("name"));
        assertEquals("struct:Pose2d[]", c.getString("type"));
        assertEquals("m", c.getString("unit"));
        assertEquals("on change", c.getString("policy"));

        a.reply("SUB /Odometry/Robot,/Auto/Path rate=50");
        hub.tick(t + 1);
        assertEquals("DATA " + log.micros(t + 1) + ",,", a.last());
        one.set(1.25, -0.5, 3.0);
        path.set(new double[] {1, 2.5}, new double[] {0, -1}, new double[] {0.5, Math.PI}, 2);
        hub.tick(t + 30_000_000L);
        assertEquals("DATA " + log.micros(t + 30_000_000L) + ",1.25;-0.5;3.0,1.0;0.0;0.5|2.5;-1.0;" + Math.PI, a.last());
        path.set(new double[] {4}, new double[] {5}, new double[] {6}, 1);
        hub.tick(t + 60_000_000L);
        assertEquals("DATA " + log.micros(t + 60_000_000L) + ",1.25;-0.5;3.0,4.0;5.0;6.0", a.last());
        path.set(null, null, null, 0);                                    // empty: an empty field
        hub.tick(t + 90_000_000L);
        assertEquals("DATA " + log.micros(t + 90_000_000L) + ",1.25;-0.5;3.0,", a.last());
    }

    // ---- EVENT / RUN -----------------------------------------------------------------------------------

    @Test public void eventsArePushedWithTheirTimeOnTheLogsClock() {
        long t = openFull();
        a.reply("HOWDY");
        a.drain();
        long before = log.micros(System.nanoTime());
        log.event("Support", "pose reset\r\nin the corner");
        log.event("Fault", "");
        long after = log.micros(System.nanoTime());
        hub.tick(t + 1);
        List<String> out = a.drain();
        assertEquals(2, out.size());
        String[] parts = out.get(0).split(" ", 3);
        assertEquals("EVENT", parts[0]);
        long micros = Long.parseLong(parts[1]);
        assertTrue(micros >= before && micros <= after);
        assertEquals("Support: pose reset  in the corner", parts[2]);
        assertTrue(out.get(1), out.get(1).matches("EVENT \\d+ Fault"));
    }

    @Test public void aClientConnectingMidRunGetsTheRunsEventsAfterTheDescribe() throws Exception {
        long t = openFull();
        a.reply("HOWDY");
        a.drain();
        log.event("START", "");
        log.event("Support", "pose reset");
        log.event("Shot", "1");
        hub.tick(t + 1);
        List<String> live = a.drain();
        assertEquals(3, live.size());

        Fake late = new Fake(hub, tmp.getRoot());
        List<String> out = late.say("HOWDY");
        assertEquals(4, out.size());
        describe(out.get(0));                                            // the reply first
        assertEquals(live, out.subList(1, 4));                           // then the same lines: text and time
        assertTrue(out.get(1), out.get(1).matches("EVENT \\d+ START"));
        assertEquals(3, late.droppable.size());                          // ordinary EVENT lines (droppable)

        log.event("Shot", "2");                                          // not fanned out yet: not in the backlog
        assertEquals(4, late.say("HOWDY").size());                       // a second HOWDY repeats them
        late.drain();
        hub.tick(t + 2);
        List<String> next = late.drain();                                // then live pushes, each once
        assertEquals(1, next.size());
        assertTrue(next.get(0), next.get(0).endsWith(" Shot: 2"));
    }

    @Test public void theEventBacklogKeepsTheLatestTwoHundred() {
        long t = openFull();
        for (int i = 0; i < LiveHub.RECENT_EVENTS + 50; i++) log.event("Spam", "" + i);
        hub.tick(t + 1);
        List<String> out = a.say("HOWDY");
        assertEquals(1 + LiveHub.RECENT_EVENTS, out.size());
        for (int i = 0; i < LiveHub.RECENT_EVENTS; i++) {
            assertTrue(out.get(1 + i), out.get(1 + i).endsWith(" Spam: " + (50 + i)));
        }
        long last = -1;
        for (String line : out.subList(1, out.size())) {
            long micros = Long.parseLong(line.split(" ")[1]);
            assertTrue(micros >= last);
            last = micros;
        }
    }

    @Test public void theEventBacklogIsClearedWhenTheLogDetaches() throws Exception {
        long t = openFull();
        log.event("Support", "first run");
        hub.tick(t + 1);
        log.close();
        long t2 = Fake.settle(hub, t + 2);
        List<String> out = a.say("HOWDY");
        assertEquals(1, out.size());                                     // no run: no events
        assertTrue(describe(out.get(0)).isNull("run"));
        log = MatchLog.open(tmp.getRoot(), "Qual2 Auto", RunInfo.of("BLUE", "b43"));
        log.event("Support", "second run");
        hub.tick(t2 + 1);
        Fake late = new Fake(hub, tmp.getRoot());
        out = late.say("HOWDY");
        assertEquals(2, out.size());
        assertEquals("Qual2 Auto", describe(out.get(0)).getJSONObject("run").getString("opMode"));
        assertTrue(out.get(1), out.get(1).endsWith(" Support: second run"));
    }

    @Test public void phaseChangesArePushedAsRun() throws Exception {
        long t = openFull();
        a.reply("HOWDY");
        a.drain();
        log.phase("RUN");
        log.phase("RUN");                                                // no change: nothing
        log.phase("ENDGAME");
        hub.tick(t + 1);
        assertEquals(Arrays.asList("RUN {\"opMode\":\"Qual2 TeleOp\",\"phase\":\"RUN\"}",
                "RUN {\"opMode\":\"Qual2 TeleOp\",\"phase\":\"ENDGAME\"}"), a.drain());
        assertEquals("ENDGAME", describeQuietly().getJSONObject("run").getString("phase"));
    }

    @Test public void pushesWaitForHowdy() {
        long t = openFull();
        log.event("Support", "before howdy");
        log.phase("RUN");
        hub.tick(t + 1);
        assertTrue(a.lines.isEmpty());
    }

    @Test public void eventsAndDataMayBeDroppedButRepliesMayNot() {
        long t = openFull();
        a.reply("HOWDY");
        a.reply("SUB ALL");
        a.drain();
        log.event("X", "y");
        log.phase("RUN");
        hub.tick(t + 1);
        assertEquals(2, a.droppable.size());                             // the EVENT and the DATA
        assertTrue(a.droppable.get(0).startsWith("EVENT "));
        assertTrue(a.droppable.get(1).startsWith("DATA "));
        assertEquals(3, a.lines.size());                                 // RUN went through send()
    }

    @Test public void theRobotLoopsQueueIsBoundedAndCounted() {
        long t = openFull();
        a.reply("HOWDY");
        a.drain();
        for (int i = 0; i < LiveHub.PUSH_CAPACITY + 10; i++) log.event("Spam", "" + i);
        assertEquals(10, hub.pushesDropped());
        hub.tick(t + 1);
        assertEquals(LiveHub.PUSH_CAPACITY, a.starting("EVENT").size());
    }

    // ---- Other commands --------------------------------------------------------------------------------

    @Test public void removedAndUnknownCommands() {
        assertEquals("ERR unknown HELLO", a.reply("HELLO"));
        assertEquals("ERR unknown FIELDS", a.reply("FIELDS"));
        assertEquals("ERR unknown LISTCFG", a.reply("LISTCFG"));
        assertEquals("ERR unknown FOO", a.reply("  FOO bar baz  "));
    }

    @Test public void emptyLinesGetNoReply() {
        Fake.assertNoReply(a, "");
        Fake.assertNoReply(a, "   \t ");
    }

    @Test public void pingEchoes() {
        assertEquals("PONG", a.reply("PING"));
        assertEquals("PONG 12 34", a.reply("ping 12 34"));
    }

    @Test public void aLineTooLongIsAnError() {
        a.session.tooLong();
        assertEquals("ERR invalid line too long", a.last());
    }

    // ---- LOGS / GETLOG / DELLOG --------------------------------------------------------------------------

    @Test public void logsListsWpilogFilesNewestFirstWithTheirHeader() throws Exception {
        MatchLog older = MatchLog.open(tmp.getRoot(), "Old \"Auto\"", RunInfo.of("BLUE", "b1"));
        older.close();
        File renamed = new File(tmp.getRoot(), "2020_01_01__00_00_00__Old_Auto.wpilog");
        assertTrue(older.file().renameTo(renamed));
        open();
        assertTrue(new File(tmp.getRoot(), "notes.txt").createNewFile());
        assertTrue(new File(tmp.getRoot(), "sub").mkdir());
        java.nio.file.Files.write(new File(tmp.getRoot(), "2019_01_01__junk.wpilog").toPath(), new byte[] {1, 2, 3});

        String reply = a.reply("LOGS");
        assertTrue(reply.startsWith("LOGLIST ["));
        JSONArray list = new JSONArray(reply.substring("LOGLIST ".length()));
        assertEquals(3, list.length());
        JSONObject now = list.getJSONObject(0);
        assertTrue(reply, reply.matches("LOGLIST \\[\\{\"name\":\"[^\"]+\",\"size\":\\d+,\"opMode\":\"Qual2 TeleOp\",\"started\":\"[^\"]+\",\"recording\":true\\},.*"));
        assertEquals(log.file().getName(), now.getString("name"));
        assertEquals("Qual2 TeleOp", now.getString("opMode"));
        assertEquals(log.info().get("started"), now.getString("started"));
        assertTrue(now.getBoolean("recording"));
        JSONObject old = list.getJSONObject(1);
        assertEquals(renamed.getName(), old.getString("name"));
        assertEquals(renamed.length(), old.getLong("size"));
        assertEquals("Old \"Auto\"", old.getString("opMode"));
        assertFalse(old.getBoolean("recording"));
        JSONObject junk = list.getJSONObject(2);
        assertEquals("", junk.getString("opMode"));
        assertEquals(3, junk.getLong("size"));
    }

    @Test public void logsOfAnEmptyOrMissingFolder() {
        assertEquals("LOGLIST []", a.reply("LOGS"));
        Fake none = new Fake(hub, new File(tmp.getRoot(), "missing"));
        assertEquals("LOGLIST []", none.reply("LOGS"));
    }

    @Test public void getlogSendsTheHeaderThenExactlyTheFile() throws Exception {
        MatchLog done = MatchLog.open(tmp.getRoot(), "Done", RunInfo.of("RED", "b"));
        done.number("/A/B", "").set(1);
        done.close();
        String name = done.file().getName();
        assertEquals("LOGDATA " + name + " " + done.file().length(), a.reply("GETLOG " + name));
        assertEquals(done.file(), a.files.get(0));
        assertEquals(done.file().length(), (long) a.sizes.get(0));
    }

    @Test public void getlogOfARecordingFileSendsItsCurrentSize() throws Exception {
        open();
        MatchLog.Number n = log.number("/A/B", "");
        for (int i = 0; i < 100; i++) n.set(i);
        Thread.sleep(300);                                                // the writer saves every 250 ms
        long size = log.file().length();
        assertTrue(size > 0);
        String reply = a.reply("GETLOG " + log.file().getName());
        long sent = Long.parseLong(reply.substring(reply.lastIndexOf(' ') + 1));
        assertTrue(sent >= size);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        assertTrue(LiveServer.copy(log.file(), sent, bytes, new byte[100]));
        assertEquals(sent, bytes.size());
        WpiLogTestReader r = new WpiLogTestReader(bytes.toByteArray());    // a valid prefix
        assertEquals("Qual2 TeleOp", new JSONObject(r.header).getString("opMode"));
    }

    @Test public void getlogRefusesNamesOutsideTheFolder() throws Exception {
        File outside = new File(tmp.getRoot().getParentFile(), "outside-" + System.nanoTime() + ".wpilog");
        assertTrue(outside.createNewFile());
        try {
            for (String bad : Arrays.asList("", "x.txt", ".wpilog", ".hidden.wpilog", "../" + outside.getName(),
                    outside.getAbsolutePath(), "a/b.wpilog", "a\\b.wpilog", "C:x.wpilog", "x.wpilog\u0000", "x\u0000y.wpilog", "x\u0007.wpilog", "x\ry.wpilog")) {
                String r = a.reply("GETLOG " + bad);
                assertTrue("[" + bad + "] -> " + r, r.startsWith("ERR invalid"));
                r = a.reply("DELLOG " + bad);
                assertTrue("[" + bad + "] -> " + r, r.startsWith("ERR invalid"));
            }
            assertEquals("ERR unknown no such log: nope.wpilog", a.reply("GETLOG nope.wpilog"));
            assertTrue(outside.exists());
            File link = new File(tmp.getRoot(), "link.wpilog");
            boolean linked;
            try {
                java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath());
                linked = true;
            } catch (Exception e) {
                linked = false;                                           // no symlinks here: skip that part
            }
            if (linked) {
                assertEquals("ERR unknown no such log: link.wpilog", a.reply("GETLOG link.wpilog"));
                assertEquals("ERR unknown no such log: link.wpilog", a.reply("DELLOG link.wpilog"));
                assertTrue(outside.exists());
            }
        } finally {
            outside.delete();
        }
    }

    @Test public void dellogDeletesFinishedLogsOnly() {
        MatchLog done = MatchLog.open(tmp.getRoot(), "Done", RunInfo.of("RED", "b"));
        done.close();
        open();
        assertEquals("ERR busy still recording: " + log.file().getName(), a.reply("DELLOG " + log.file().getName()));
        assertTrue(log.file().exists());
        assertEquals("OK", a.reply("DELLOG " + done.file().getName()));
        assertFalse(done.file().exists());
        assertEquals("ERR unknown no such log: " + done.file().getName(), a.reply("DELLOG " + done.file().getName()));
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private MatchLog.Channel find(String name) {
        for (MatchLog.Channel c : log.channels()) if (c.name().equals(name)) return c;
        throw new AssertionError(name);
    }

    private JSONObject describeQuietly() {
        try {
            return describe(Session.describe(hub.description(), 100));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
