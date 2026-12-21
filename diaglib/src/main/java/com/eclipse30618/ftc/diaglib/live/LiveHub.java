package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The protocol-neutral core of the live server: which {@link MatchLog} is attached, what the clients are
 * told about it (a {@link Description} with a revision), and the events, tune changes and phase changes to
 * fan out. It has no sockets and no thread of its own: whoever owns it calls {@link #tick(long)} every few
 * milliseconds (the {@link LiveServer}'s thread; tests call it by hand). Clients of any protocol implement
 * {@link Client}.
 *
 * <p>The robot loop only ever touches {@link #onEvent}, {@link #onTune} and {@link #onPhase} (through the
 * log's listener) and {@link #attached}/{@link #detached} (at open and close): each is one lock-free queue
 * offer or a volatile write. Values are never handed over; {@link #tick} reads each channel's latest value.
 */
public final class LiveHub implements MatchLog.Watcher, MatchLog.Listener {
    /** A changed channel list is described once it has been unchanged this long... */
    static final long SETTLE_NS = 100_000_000L;
    /** ...or this long after the first change, whichever comes first. */
    static final long MAX_SETTLE_NS = 500_000_000L;
    static final int PUSH_CAPACITY = 4096;
    /** How many of the described log's latest events a client gets after its {@code HOWDY}. */
    static final int RECENT_EVENTS = 200;

    /** What clients are told: immutable, replaced (with {@code revision + 1}) when anything in it changes. */
    public static final class Description {
        public final int revision;
        /** The attached log, or null between OpModes. */
        public final MatchLog log;
        public final List<MatchLog.Channel> channels;
        public final List<MatchLog.Tunable> tunables;
        /** True when {@code SET} would be refused (tuning off, or no log). */
        public final boolean readonly;
        /** One JSON object per running camera tunnel. */
        public final List<String> cameras;
        final int camerasVersion;

        Description(int revision, MatchLog log, List<MatchLog.Channel> channels, boolean readonly,
                List<String> cameras, int camerasVersion) {
            this.revision = revision;
            this.log = log;
            this.channels = channels;
            List<MatchLog.Tunable> t = new ArrayList<>();
            for (MatchLog.Channel c : channels) if (c instanceof MatchLog.Tunable) t.add((MatchLog.Tunable) c);
            this.tunables = Collections.unmodifiableList(t);
            this.readonly = readonly;
            this.cameras = cameras;
            this.camerasVersion = camerasVersion;
        }

        public MatchLog.Tunable tunable(String name) {
            for (MatchLog.Tunable t : tunables) if (t.name().equals(name)) return t;
            return null;
        }
    }

    /** Something that happened in the attached log, to fan out to the clients. */
    public static final class Push {
        public enum Kind { EVENT, TUNE, PHASE }

        public final Kind kind;
        public final MatchLog log;
        /** EVENT: on the log's clock. */
        public final long micros;
        /** EVENT: the event text; PHASE: the new phase. */
        public final String text;
        /** TUNE. */
        public final MatchLog.Tunable tunable;
        public final double value;

        Push(Kind kind, MatchLog log, long micros, String text, MatchLog.Tunable tunable, double value) {
            this.kind = kind;
            this.log = log;
            this.micros = micros;
            this.text = text;
            this.tunable = tunable;
            this.value = value;
        }
    }

    /** One connected client, of any protocol. Called on the hub's thread with {@link #lock} held. */
    public interface Client {
        /** The description changed (a new revision). */
        void described(Description d);

        /** Something happened in the described log. */
        void pushed(Description d, Push p);

        /** Time to send samples, if due. */
        void tick(Description d, long nowNanos);
    }

    /** Held while the description changes and while clients are called; take it to read and reply consistently. */
    public final Object lock = new Object();

    private final int maxRateHz;
    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Push> pushes = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pushCount = new AtomicInteger();
    private final AtomicLong pushesDropped = new AtomicLong();
    private volatile MatchLog attached;
    private volatile boolean tuning;
    private volatile boolean watching;
    private Description described;                       // under lock
    private final ArrayDeque<Push> recent = new ArrayDeque<>();   // under lock: described.log's latest events
    private boolean pending;                             // under lock: a change waits to be described
    private long pendingSince, lastChangeAt;             // under lock
    private Object pendingLog, pendingChannels;          // under lock: the last differing state seen
    private Boolean pendingReadonly;
    private int pendingCameras;

    public LiveHub(int maxRateHz) {
        this.maxRateHz = Math.max(1, maxRateHz);
        int cameras = LiveCameras.version();                  // before the list: a change in between re-describes
        described = new Description(1, null, Collections.<MatchLog.Channel>emptyList(), true, LiveCameras.list(), cameras);
    }

    public int maxRateHz() { return maxRateHz; }

    // ---- Lifetime --------------------------------------------------------------------------------------

    /**
     * Starts following {@link MatchLog}: the log open now (if any) and every log opened from now on attaches.
     * With {@code allowTuning}, attached logs accept tunable changes.
     */
    public void start(boolean allowTuning) {
        tuning = allowTuning;
        watching = true;
        MatchLog.watch(this);
        MatchLog now = MatchLog.current();
        if (now != null && now.isOpen()) attached(now);
    }

    /** Stops following: the attached log loses its listener and becomes read-only. */
    public void stop() {
        watching = false;
        MatchLog.watch(null);
        MatchLog log = attached;
        attached = null;
        if (log != null) release(log);
    }

    /** Attaches one log directly (tests, or code that opens logs without {@link MatchLog#current()}). */
    @Override public void attached(MatchLog log) {
        if (log == null) return;
        MatchLog was = attached;
        if (was == log) return;
        if (was != null) release(was);
        attached = log;
        log.listen(this);
        log.allowTuning(tuning);
    }

    @Override public void detached(MatchLog log) {
        if (attached == log) {
            attached = null;
            release(log);
        }
    }

    private void release(MatchLog log) {
        log.listen(null);
        log.allowTuning(false);
    }

    public MatchLog attachedLog() { return attached; }
    public boolean watching() { return watching; }

    public void addClient(Client c) { clients.add(c); }
    public void removeClient(Client c) { clients.remove(c); }
    public int clientCount() { return clients.size(); }
    /** Events, tune and phase changes the robot loop could not hand over (the hub's queue was full). */
    public long pushesDropped() { return pushesDropped.get(); }

    /**
     * The described log's latest events (at most {@link #RECENT_EVENTS}), oldest first, for a client that
     * connects in the middle of a run. Kept on the hub's thread as events are fanned out; emptied when the
     * described log changes. Hold {@link #lock} to keep it consistent with {@link #description()}.
     */
    public List<Push> recentEvents() {
        synchronized (lock) {
            return new ArrayList<>(recent);
        }
    }

    /** The description clients have been told (hold {@link #lock} to keep it while replying). */
    public Description description() {
        synchronized (lock) {
            return described;
        }
    }

    // ---- From the robot loop (MatchLog.Listener) -------------------------------------------------------

    @Override public void onEvent(MatchLog log, long micros, String text) {
        offer(new Push(Push.Kind.EVENT, log, micros, text, null, 0));
    }

    @Override public void onTune(MatchLog log, MatchLog.Tunable tunable, double value) {
        offer(new Push(Push.Kind.TUNE, log, 0, null, tunable, value));
    }

    @Override public void onPhase(MatchLog log, String phase) {
        offer(new Push(Push.Kind.PHASE, log, 0, phase, null, 0));
    }

    private void offer(Push p) {
        if (pushCount.incrementAndGet() > PUSH_CAPACITY) {
            pushCount.decrementAndGet();
            pushesDropped.incrementAndGet();
            return;
        }
        pushes.offer(p);
    }

    // ---- The hub's thread ------------------------------------------------------------------------------

    /** Fans out what happened, updates the description if it changed, then lets each client sample. */
    public void tick(long nowNanos) {
        synchronized (lock) {
            Push p;
            while ((p = pushes.poll()) != null) {
                pushCount.decrementAndGet();
                if (p.log != described.log) {
                    if (p.log != attached) continue;            // from a log no longer shown
                    describe(nowNanos);                         // the new log speaks: describe it first
                }
                if (p.kind == Push.Kind.EVENT) {
                    if (recent.size() >= RECENT_EVENTS) recent.removeFirst();
                    recent.addLast(p);
                }
                for (Client c : clients) {
                    try {
                        c.pushed(described, p);
                    } catch (RuntimeException ignored) {
                        // one client never stops the others
                    }
                }
            }
            refresh(nowNanos);
            for (Client c : clients) {
                try {
                    c.tick(described, nowNanos);
                } catch (RuntimeException ignored) {
                    // one client never stops the others
                }
            }
        }
    }

    private void refresh(long now) {
        MatchLog log = attached;
        List<MatchLog.Channel> channels = log == null ? Collections.<MatchLog.Channel>emptyList() : log.channels();
        boolean readonly = log == null || !log.tuningAllowed() || !log.isOpen();
        int cameras = LiveCameras.version();
        if (log == described.log && channels == described.channels && readonly == described.readonly
                && cameras == described.camerasVersion) {
            pending = false;
            return;
        }
        if (log == null && described.log != null) {             // detached: say so at once
            describe(now);
            return;
        }
        if (!pending) {
            pending = true;
            pendingSince = now;
            lastChangeAt = now;
        } else if (log != pendingLog || channels != pendingChannels || !Boolean.valueOf(readonly).equals(pendingReadonly)
                || cameras != pendingCameras) {
            lastChangeAt = now;
        }
        pendingLog = log;
        pendingChannels = channels;
        pendingReadonly = readonly;
        pendingCameras = cameras;
        if (now - lastChangeAt >= SETTLE_NS || now - pendingSince >= MAX_SETTLE_NS) describe(now);
    }

    /** Replaces the description with the current state, with the next revision, and tells every client. */
    private void describe(long now) {
        MatchLog log = attached;
        List<MatchLog.Channel> channels = log == null ? Collections.<MatchLog.Channel>emptyList() : log.channels();
        boolean readonly = log == null || !log.tuningAllowed() || !log.isOpen();
        int cameras = LiveCameras.version();                  // before the list: a change in between re-describes
        if (log != described.log) recent.clear();              // another log (or none): its events aren't ours
        described = new Description(described.revision + 1, log, channels, readonly, LiveCameras.list(), cameras);
        pending = false;
        pendingLog = pendingChannels = null;
        pendingReadonly = null;
        for (Client c : clients) {
            try {
                c.described(described);
            } catch (RuntimeException ignored) {
                // one client never stops the others
            }
        }
    }
}
