package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.io.File;

/**
 * The app's live servers: one {@link LiveHub} (and its thread, {@link HubThread}) feeding the protocol-3
 * {@link LiveServer} (dashboards, TCP 5599). They are switched on and off together by
 * {@link LiveServer#setEnabled} ("Enable DiagServer" / "Disable DiagServer").
 */
public final class LiveServers {
    private static LiveServers instance;

    private final HubThread hubs;
    private final LiveServer live;

    /** Servers on {@code port} (0 = any free port) sharing one hub. */
    LiveServers(int port, File logFolder, int maxRateHz) {
        hubs = new HubThread(maxRateHz);
        live = new LiveServer(port, logFolder, hubs);
    }

    /** The app's servers (port 5599); not started by this. */
    public static synchronized LiveServers get() {
        if (instance == null) instance = new LiveServers(LiveServer.PORT, MatchLog.defaultFolder(), LiveServer.MAX_RATE_HZ);
        return instance;
    }

    static synchronized void useInstance(LiveServers s) { instance = s; }     // tests

    public LiveServer live() { return live; }
    /** The hub the servers are fed from. */
    public LiveHub hub() { return hubs.hub; }

    public void start() {
        live.start();
    }

    /** Stops them; the attached log's tunables become read-only. */
    public void stop() {
        live.stop();
    }

    public boolean isRunning() { return live.isRunning(); }
}
