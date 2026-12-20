package com.eclipse30618.ftc.diaglib.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import com.qualcomm.robotcore.eventloop.opmode.OpMode;
import com.qualcomm.robotcore.eventloop.opmode.OpModeManager;
import com.qualcomm.robotcore.eventloop.opmode.OpModeRegistrar;
import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMeta;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The on/off switch: the settings file, the registered OpModes, and what switching does to an attached log. */
public final class SwitchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private LiveSettings settings;
    private LiveServers app;
    private LiveServer server;
    private RlogServer rlog;

    @Before public void setUp() {
        settings = new LiveSettings(new File(tmp.getRoot(), "FIRST/diaglib/settings.properties"));
        LiveServer.useSettings(settings);
        app = new LiveServers(0, 0, tmp.getRoot(), 100);  // never binds 5599/5800; in a sandbox it just keeps retrying
        LiveServers.useInstance(app);
        server = app.live();
        rlog = app.rlog();
    }

    @After public void tearDown() {
        app.stop();
        LiveServers.useInstance(null);
        LiveServer.useSettings(new LiveSettings(LiveSettings.defaultFile()));
    }

    @Test public void theServerIsOffUntilSwitchedOnAndTheChoiceIsSaved() throws Exception {
        assertFalse(settings.file().exists());
        assertFalse(LiveServer.enabled());
        LiveServer.startIfEnabled();
        assertFalse(server.isRunning());
        assertEquals("off", server.status());

        LiveServer.setEnabled(true);
        assertTrue(server.isRunning());
        assertTrue(rlog.isRunning());                                      // one switch for both
        assertTrue(LiveServer.enabled());
        String saved = new String(Files.readAllBytes(settings.file().toPath()), StandardCharsets.UTF_8);
        assertTrue(saved, saved.contains("live.enabled=true"));
        assertTrue(new LiveSettings(settings.file()).enabled());           // read back as after a restart

        LiveServer.setEnabled(false);
        assertFalse(server.isRunning());
        assertFalse(rlog.isRunning());
        assertEquals("off", rlog.status());
        assertFalse(new LiveSettings(settings.file()).enabled());
    }

    @Test public void theRlogPortComesFromTheSettingsFileElseTheDefault() throws Exception {
        assertEquals(RlogServer.DEFAULT_PORT, settings.rlogPort());
        assertEquals(5800, RlogServer.DEFAULT_PORT);
        assertEquals(SharedPort.PORT, RlogServer.DEFAULT_PORT);
        settings.file().getParentFile().mkdirs();
        for (String bad : new String[] {"", "abc", "0", "65536", "-1", "5810.5", "123456"}) {
            Files.write(settings.file().toPath(), ("rlog.port=" + bad + "\n").getBytes(StandardCharsets.UTF_8));
            assertEquals(bad, RlogServer.DEFAULT_PORT, settings.rlogPort());
        }
        Files.write(settings.file().toPath(), "rlog.port = 5820 \nlive.enabled=false\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(5820, settings.rlogPort());
        assertTrue(settings.setEnabled(true));                             // switching keeps the port
        assertEquals(5820, new LiveSettings(settings.file()).rlogPort());
        assertTrue(new LiveSettings(settings.file()).enabled());
    }

    @Test public void bothServersShareOneHubAndItStopsWithTheLast() {
        MatchLog log = MatchLog.open(tmp.getRoot(), "T", RunInfo.of("RED", "b"));
        try {
            assertSame(server.hub(), app.hub());
            rlog.start();                                                  // the RLOG server alone runs the hub
            assertEquals(log, app.hub().attachedLog());
            assertTrue(log.tuningAllowed());
            server.start();
            server.stop();                                                 // the other still uses it
            assertEquals(log, app.hub().attachedLog());
            assertTrue(log.tuningAllowed());
            rlog.stop();
            assertEquals(null, app.hub().attachedLog());
            assertFalse(log.tuningAllowed());
        } finally {
            log.close();
        }
    }

    @Test public void aMissingOrBrokenSettingsFileMeansOff() throws Exception {
        assertFalse(settings.enabled());
        settings.file().getParentFile().mkdirs();
        Files.write(settings.file().toPath(), "live.enabled=maybe\n".getBytes(StandardCharsets.UTF_8));
        assertFalse(settings.enabled());
        Files.write(settings.file().toPath(), "live.enabled = TRUE \n".getBytes(StandardCharsets.UTF_8));
        assertTrue(settings.enabled());
        Files.write(settings.file().toPath(), new byte[] {'\\', 'u', 'z'});    // a bad escape
        assertFalse(settings.enabled());
    }

    @Test public void anAttachedLogIsTunableOnlyWhileTheServerRuns() {
        MatchLog log = MatchLog.open(tmp.getRoot(), "T", RunInfo.of("RED", "b"));
        try {
            final double[] p = {0.1};
            MatchLog.Tunable t = log.tunable("/A/P", "", 0, 1, () -> p[0], v -> p[0] = v);
            assertFalse(log.tuningAllowed());
            server.start();                                                // attaches the log open now
            assertTrue(log.tuningAllowed());
            assertEquals(log, server.hub().attachedLog());
            assertEquals(MatchLog.Tunable.Result.OK, t.apply(0.2));
            server.stop();
            assertFalse(log.tuningAllowed());
            assertEquals(MatchLog.Tunable.Result.READONLY, t.apply(0.3));
            assertEquals(0.2, p[0], 0);

            server.start();
            MatchLog next = MatchLog.open(tmp.getRoot(), "U", RunInfo.of("BLUE", "b"));   // attaches when opened
            assertEquals(next, server.hub().attachedLog());
            assertFalse(log.tuningAllowed());                              // no longer shown
            assertTrue(next.tuningAllowed());
            next.close();
            assertEquals(null, server.hub().attachedLog());
        } finally {
            log.close();
        }
    }

    @Test public void startAndStopTwiceAreHarmless() {
        server.start();
        server.start();
        assertTrue(server.isRunning());
        server.stop();
        server.stop();
        assertFalse(server.isRunning());
        assertEquals(-1, server.localPort());
    }

    // ---- The OpModes -----------------------------------------------------------------------------------

    /** Records what an @OpModeRegistrar method registers. */
    private static final class Manager implements OpModeManager {
        final List<OpModeMeta> metas = new ArrayList<>();
        final List<OpMode> opModes = new ArrayList<>();

        @Override public void register(String name, Class<? extends OpMode> c) { throw new AssertionError(); }
        @Override public void register(OpModeMeta meta, Class<? extends OpMode> c) { throw new AssertionError(); }
        @Override public void register(String name, OpMode o) { throw new AssertionError(); }

        @Override public void register(OpModeMeta meta, OpMode o) {
            metas.add(meta);
            opModes.add(o);
        }
    }

    @Test public void theRegistrarIsWhatTheSdkLooksFor() throws Exception {
        // AnnotatedOpModeClassFilter.filterOpModeRegistrarMethods (RobotCore 11.1): public static, not abstract,
        // annotated @OpModeRegistrar, one parameter (the manager) or two (Context, manager); top-level class.
        Method m = DiagServerOpModes.class.getMethod("register", OpModeManager.class);
        assertTrue(Modifier.isStatic(m.getModifiers()) && Modifier.isPublic(m.getModifiers()));
        assertTrue(m.isAnnotationPresent(OpModeRegistrar.class));
        assertFalse(DiagServerOpModes.class.getName().contains("$"));
    }

    @Test public void enableAndDisableAreTeleOpsInTheDiaglibGroup() {
        Manager manager = new Manager();
        DiagServerOpModes.register(manager);
        assertFalse(server.isRunning());                                   // saved off: not started
        assertEquals(2, manager.metas.size());
        assertEquals("Enable DiagServer", manager.metas.get(0).name);
        assertEquals("Disable DiagServer", manager.metas.get(1).name);
        for (OpModeMeta meta : manager.metas) {
            assertEquals("diaglib", meta.group);
            assertEquals(OpModeMeta.Flavor.TELEOP, meta.flavor);
        }

        manager.opModes.get(0).init();                                     // INIT on "Enable DiagServer"
        assertTrue(server.isRunning());
        assertTrue(settings.enabled());
        manager.opModes.get(0).loop();                                     // no telemetry here: still fine
        manager.opModes.get(1).init();                                     // INIT on "Disable DiagServer"
        assertFalse(server.isRunning());
        assertFalse(rlog.isRunning());
        assertFalse(settings.enabled());
    }

    @Test public void theRegistrarStartsTheServerAtAppStartWhenSavedOn() {
        assertTrue(settings.setEnabled(true));
        DiagServerOpModes.register(new Manager());
        assertTrue(server.isRunning());
        assertTrue(rlog.isRunning());
    }
}
