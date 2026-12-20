package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.io.File;

/**
 * The app's live servers: one {@link LiveHub} (and its thread, {@link HubThread}) feeding the protocol-3
 * {@link LiveServer} (dashboards, TCP 5599) and the {@link RlogServer} (AdvantageScope, TCP 5800 shared with the
 * Limelight tunnel by {@link SharedPort}, or {@code rlog.port} in {@code FIRST/diaglib/settings.properties}). They
 * are switched on and off together by
 * {@link LiveServer#setEnabled} ("Enable DiagServer" / "Disable DiagServer"); either can fail to bind its
 * port without affecting the other.
 */
public final class LiveServers {
    private static LiveServers instance;

    private final HubThread hubs;
    private final LiveServer live;
    private final RlogServer rlog;

    /** Servers on {@code port} and {@code rlogPort} (0 = any free port) sharing one hub. */
    LiveServers(int port, int rlogPort, File logFolder, int maxRateHz) {
        hubs = new HubThread(maxRateHz);
        live = new LiveServer(port, logFolder, hubs);
        rlog = new RlogServer(rlogPort, hubs);
    }

    /** The app's servers (ports 5599 and the RLOG port read from the settings at first use); not started by this. */
    public static synchronized LiveServers get() {
        if (instance == null) {
            instance = new LiveServers(LiveServer.PORT, LiveServer.settings().rlogPort(), MatchLog.defaultFolder(),
                    LiveServer.MAX_RATE_HZ);
        }
        return instance;
    }

    static synchronized void useInstance(LiveServers s) { instance = s; }     // tests

    public LiveServer live() { return live; }
    public RlogServer rlog() { return rlog; }
    /** The hub both servers are fed from. */
    public LiveHub hub() { return hubs.hub; }

    public void start() {
        live.start();
        rlog.start();
    }

    /** Stops both; the attached log's tunables become read-only. */
    public void stop() {
        live.stop();
        rlog.stop();
    }

    public boolean isRunning() { return live.isRunning() || rlog.isRunning(); }
}
