package com.eclipse30618.ftc.diaglib.live;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One {@link LiveHub} and the low-priority thread that ticks it, shared by every server fed from it. The
 * app has one ({@link LiveServers}): the protocol-3 {@link LiveServer} and the {@link RlogServer} both
 * {@link #join} it, so there is one {@link com.eclipse30618.ftc.diaglib.log.MatchLog} watcher, one listener per
 * log and one thread reading the latest values, however many servers and clients there are.
 *
 * <p>The hub runs (follows {@code MatchLog}, with tuning allowed) while at least one server has joined, and
 * stops (the attached log becomes read-only) when the last one leaves. It ticks every 5 ms while any server
 * has a client, every 50 ms while none has.
 */
final class HubThread {
    static final long TICK_MS = 5, IDLE_TICK_MS = 50;

    /** A server fed from the hub. Called on the hub's thread, outside the hub's lock. */
    interface User {
        /** Its connected clients now. */
        int clients();

        /** After each tick: drop clients that stopped reading or went quiet. */
        void afterTick(long nowNanos);
    }

    /** One start-to-stop span; a thread from an earlier span sees its own switched off and ends. */
    private static final class Run {
        volatile boolean on = true;
    }

    final LiveHub hub;
    private final CopyOnWriteArrayList<User> users = new CopyOnWriteArrayList<>();
    private Run run;                                       // under this; null while stopped
    private Thread thread;                                 // under this

    HubThread(int maxRateHz) {
        this.hub = new LiveHub(maxRateHz);
    }

    /** Adds a server; the first one starts the hub and its thread (and attaches the log open now). */
    synchronized void join(User u) {
        if (users.contains(u)) return;
        users.add(u);
        if (run != null) return;
        final Run r = new Run();
        run = r;
        hub.start(true);
        thread = new Thread(() -> loop(r), "DiagServer live");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    /** Removes a server; the last one stops the hub (the attached log becomes read-only) and its thread. */
    void leave(User u) {
        Thread t;
        synchronized (this) {
            if (!users.remove(u) || !users.isEmpty() || run == null) return;
            run.on = false;
            run = null;
            hub.stop();
            t = thread;
            thread = null;
        }
        t.interrupt();
        LiveServer.joinQuietly(t);
    }

    synchronized boolean isRunning() {
        return run != null;
    }

    private void loop(Run r) {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        } catch (Throwable ignored) {
            // host JVM
        }
        while (r.on) {
            long now = System.nanoTime();
            try {
                hub.tick(now);
            } catch (RuntimeException e) {
                LiveServer.log("live server tick failed: " + e);
            }
            int clients = 0;
            for (User u : users) {
                try {
                    u.afterTick(now);
                    clients += u.clients();
                } catch (RuntimeException e) {
                    LiveServer.log("live server tick failed: " + e);
                }
            }
            if (!LiveServer.sleep(clients == 0 ? IDLE_TICK_MS : TICK_MS)) break;     // no clients: wake rarely
        }
    }
}
