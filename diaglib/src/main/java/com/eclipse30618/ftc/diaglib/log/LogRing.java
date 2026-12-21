package com.eclipse30618.ftc.diaglib.log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The background WPILOG writer behind {@link MatchLog}.
 *
 * <p>The robot loop only copies each value into a ring of reused slots, under one cheap and normally
 * uncontended lock (so a second thread logging at the same time can't corrupt it). A low-priority writer
 * thread empties the ring into a {@link WpiLogWriter}, saves every 250 ms and forces the file onto storage
 * every second ({@code FileDescriptor.sync}; that is what kept every sample through a power cut). If the
 * ring is full the newest value is dropped and counted: the loop never waits. Entry starts go through their
 * own queue and are never dropped. If storage fails, writing stops and {@link #error()} says why.
 *
 * <p>Measured on a Control Hub (QUAL2 LoggingBenchmark, 2026-12-19): 0.045–0.06 ms per loop for 30 values.
 */
final class LogRing {
    static final int CAPACITY = 1 << 14;                  // records; a power of two
    private static final int MASK = CAPACITY - 1;
    static final long FLUSH_NS = 250_000_000L, SYNC_NS = 1_000_000_000L;
    private static final int COST_SAMPLE_MASK = 63;       // time one push in 64

    static final long HOUSEKEEPING_NS = 100_000_000L;
    private static final byte BOOLEAN = 1, INT64 = 2, DOUBLE = 3, STRING = 4, EVENT = 5, POSE = 6, DOUBLES = 7;

    private final int[] ids = new int[CAPACITY];
    private final byte[] kinds = new byte[CAPACITY];
    private final long[] longs = new long[CAPACITY];
    private final double[] d0 = new double[CAPACITY], d1 = new double[CAPACITY], d2 = new double[CAPACITY];
    private final Object[] objects = new Object[CAPACITY];
    private final long[] times = new long[CAPACITY];

    private final Object lock = new Object();
    private long head;                    // next slot to fill; under lock
    private volatile long published;      // head as the writer may see it
    private volatile long tail;           // next slot the writer reads
    private int nextId = 1;               // under lock
    private final List<Start> starts = new ArrayList<>();   // under lock; drained by the writer
    private long pushed, dropped, peakDepth, costNs, costSamples;   // under lock

    private final File file;
    private final String header;
    private final long t0Ns;
    private final Thread writer;
    private volatile boolean closing;
    private volatile String error;
    private volatile long written;
    private volatile boolean robotLogWorks = true;
    private volatile int epochId;                 // /SystemStats/EpochTimeMicros, written by the writer each second
    private volatile Runnable housekeeping;       // run by the writer about every 100 ms (MatchLog's off-loop checks)

    /**
     * An entry to start, in id order; {@code schema} is set for struct schema entries. With a null {@code name}
     * it is a metadata change for an entry already started (a WPILOG set-metadata record).
     */
    private static final class Start {
        final int id;
        final String name, type;
        String metadata;                  // under lock until drained: a metadata change before then replaces it
        final byte[] schema;
        final long ns;

        Start(int id, String name, String type, String metadata, byte[] schema, long ns) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.metadata = metadata;
            this.schema = schema;
            this.ns = ns;
        }
    }

    /** Opens {@code file} on the writer thread. Timestamps in the file are microseconds since {@code t0Ns}. */
    LogRing(File file, String header, long t0Ns) {
        this.file = file;
        this.header = header;
        this.t0Ns = t0Ns;
        writer = new Thread(this::run, "diaglib log " + file.getName());
        writer.setDaemon(true);
        writer.setPriority(Thread.MIN_PRIORITY);
        writer.start();
    }

    // ---- Producer side (any thread; normally the robot loop) -------------------------------------------

    /** Starts an entry; returns its id. Never dropped. */
    int start(String name, String type, String metadata) {
        return start(name, type, metadata, null);
    }

    /** Declares a struct schema entry ({@code /.schema/struct:<name>}) with its one record. */
    void schema(String structName, String schema) {
        start("/.schema/struct:" + structName, WpiLogWriter.STRUCT_SCHEMA, "", WpiLogWriter.bytes(schema));
    }

    private int start(String name, String type, String metadata, byte[] schema) {
        long ns = System.nanoTime();
        synchronized (lock) {
            int id = nextId++;
            starts.add(new Start(id, name, type, metadata == null ? "" : metadata, schema, ns));
            return id;
        }
    }

    /**
     * Changes entry {@code id}'s metadata. While its start is still queued (the usual case: right after it was
     * declared) the start record itself gets the new metadata; once it is written, a set-metadata record follows
     * it. Never dropped; ignored once closing.
     */
    void metadata(int id, String metadata) {
        long ns = System.nanoTime();
        String m = metadata == null ? "" : metadata;
        synchronized (lock) {
            if (closing) return;
            for (int i = starts.size() - 1; i >= 0; i--) {
                Start s = starts.get(i);
                if (s.id == id) {
                    s.metadata = m;               // its start (or its last change) isn't written yet
                    return;
                }
            }
            starts.add(new Start(id, null, null, m, null, ns));
        }
    }

    void putBoolean(int id, boolean v, long ns) { push(BOOLEAN, id, v ? 1 : 0, 0, 0, 0, null, ns); }
    void putInt64(int id, long v, long ns) { push(INT64, id, v, 0, 0, 0, null, ns); }
    void putDouble(int id, double v, long ns) { push(DOUBLE, id, 0, v, 0, 0, null, ns); }
    void putString(int id, String v, long ns) { push(STRING, id, 0, 0, 0, 0, v, ns); }
    /** A string record that the writer also copies to the SDK's RobotLog (off the loop). */
    void putEvent(int id, String v, long ns) { push(EVENT, id, 0, 0, 0, 0, v, ns); }
    /** Three doubles: a WPILib {@code Pose2d} struct (x m, y m, heading rad). */
    void putPose(int id, double x, double y, double h, long ns) { push(POSE, id, 0, x, y, h, null, ns); }
    /**
     * The first {@code count} doubles of {@code v} back to back (a {@code struct:Pose2d[]} is 3 per pose). The
     * array is kept until written: pass one nobody changes afterwards.
     */
    void putDoubles(int id, double[] v, int count, long ns) { push(DOUBLES, id, count, 0, 0, 0, v, ns); }

    private void push(byte kind, int id, long l, double a, double b, double c, Object o, long ns) {
        long sampleStart = (pushed & COST_SAMPLE_MASK) == 0 ? System.nanoTime() : 0;   // racy read is fine
        synchronized (lock) {
            long depth = head - tail;
            if (depth >= CAPACITY || closing) {
                dropped++;
                return;
            }
            int i = (int) (head & MASK);
            kinds[i] = kind;
            ids[i] = id;
            longs[i] = l;
            d0[i] = a;
            d1[i] = b;
            d2[i] = c;
            objects[i] = o;
            times[i] = ns;
            head++;
            published = head;
            pushed++;
            if (depth + 1 > peakDepth) peakDepth = depth + 1;
            if (sampleStart != 0) {
                costNs += System.nanoTime() - sampleStart;
                costSamples++;
            }
        }
    }

    // ---- Writer side ----------------------------------------------------------------------------------

    private void run() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        } catch (Throwable ignored) {
            // Host unit tests: no Android scheduler.
        }
        int[] wpi = new int[64];
        double[] pose = new double[3];
        List<Start> newStarts = new ArrayList<>();
        try (FileOutputStream fos = new FileOutputStream(file)) {
            WpiLogWriter log = new WpiLogWriter(new BufferedOutputStream(fos, 1 << 16), header);
            long lastFlush = System.nanoTime(), lastSync = lastFlush, lastEpoch = lastFlush, lastChores = lastFlush;
            while (true) {
                long end = published;            // read before draining starts: every id in [tail, end) is started
                synchronized (lock) {
                    newStarts.addAll(starts);
                    starts.clear();
                }
                for (Start s : newStarts) {
                    long us = us(s.ns);
                    if (s.name == null) {
                        if (s.id < wpi.length && wpi[s.id] != 0) log.setMetadata(wpi[s.id], s.metadata, us);
                        continue;
                    }
                    if (s.id >= wpi.length) wpi = Arrays.copyOf(wpi, s.id * 2);
                    wpi[s.id] = log.startEntry(s.name, s.type, s.metadata, us);
                    if (s.schema != null) log.appendRaw(wpi[s.id], s.schema, us);
                }
                newStarts.clear();
                long t = tail;
                if (t == end) {
                    // closing is set under the lock, so once it is seen every accepted push is published.
                    if (closing && published == end && noStartsLeft()) break;
                    if (!closing) Thread.sleep(2);
                } else {
                    for (; t < end; t++) {
                        int i = (int) (t & MASK);
                        write(log, wpi[ids[i]], i, pose);
                        objects[i] = null;
                    }
                    tail = t;
                }
                long now = System.nanoTime();
                if (now - lastFlush >= FLUSH_NS) {
                    log.flush();
                    lastFlush = now;
                }
                if (now - lastSync >= SYNC_NS) {
                    fos.getFD().sync();
                    lastSync = now;
                }
                int epoch = epochId;
                if (epoch != 0 && epoch < wpi.length && wpi[epoch] != 0 && now - lastEpoch >= SYNC_NS && !closing) {
                    // Wall-clock time once a second, straight from this thread: the loop never pays for it.
                    log.appendInt64(wpi[epoch], System.currentTimeMillis() * 1000L, us(System.nanoTime()));
                    lastEpoch = now;
                }
                Runnable chores = housekeeping;
                if (chores != null && now - lastChores >= HOUSEKEEPING_NS && !closing) {
                    lastChores = now;
                    try {
                        chores.run();              // it may push into this ring: it is read on the next pass
                    } catch (Throwable ignored) {
                        // a check never stops the writer
                    }
                }
            }
            log.flush();
            fos.getFD().sync();
        } catch (IOException | InterruptedException | RuntimeException e) {
            error = e.toString();
            robotLog("diaglib log writer stopped: " + e);
        }
    }

    private boolean noStartsLeft() {
        synchronized (lock) {
            return starts.isEmpty();
        }
    }

    private void write(WpiLogWriter log, int id, int i, double[] pose) throws IOException {
        long us = us(times[i]);
        switch (kinds[i]) {
            case BOOLEAN: log.appendBoolean(id, longs[i] != 0, us); break;
            case INT64: log.appendInt64(id, longs[i], us); break;
            case DOUBLE: log.appendDouble(id, d0[i], us); break;
            case STRING: log.appendString(id, (String) objects[i], us); break;
            case EVENT:
                log.appendString(id, (String) objects[i], us);
                robotLog((String) objects[i]);
                break;
            case POSE:
                pose[0] = d0[i];
                pose[1] = d1[i];
                pose[2] = d2[i];
                log.appendDoubles(id, pose, 3, us);
                break;
            case DOUBLES:
                log.appendDoubles(id, (double[]) objects[i], (int) longs[i], us);
                break;
            default:
                return;
        }
        written++;
    }

    private long us(long ns) {
        return Math.max(0, (ns - t0Ns) / 1000);
    }

    private void robotLog(String text) {
        if (!robotLogWorks) return;
        try {
            com.qualcomm.robotcore.util.RobotLog.ii("diaglib", text);
        } catch (Throwable e) {
            robotLogWorks = false;            // host unit tests: no Android log
        }
    }

    // ---- Lifecycle and status -------------------------------------------------------------------------

    /** Refuses new values, empties the ring, saves, forces the file onto storage and stops (waits up to 2 s). */
    void close() {
        synchronized (lock) {
            closing = true;
        }
        try {
            writer.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    boolean closed() {
        return closing;
    }

    long pushed() { synchronized (lock) { return pushed; } }
    long dropped() { synchronized (lock) { return dropped; } }
    long peakDepth() { synchronized (lock) { return peakDepth; } }

    /** Mean cost of one push in nanoseconds (sampled), or 0 before the first sample. */
    double pushCostNs() {
        synchronized (lock) {
            return costSamples == 0 ? 0 : (double) costNs / costSamples;
        }
    }

    /** Values written to the file so far (entry starts not counted). */
    long written() { return written; }

    /** Null while healthy, else why the writer stopped. */
    String error() { return error; }

    File file() { return file; }

    /** Makes the writer add the wall-clock time (microseconds since 1970) to entry {@code id} once a second. */
    void epochEverySecond(int id) {
        epochId = id;
    }

    /**
     * Makes the writer run {@code r} about every 100 ms while it is open, off the robot loop (MatchLog's SDK
     * status poll and command timeouts). Exceptions are caught.
     */
    void housekeeping(Runnable r) {
        housekeeping = r;
    }

    /** Time zero of the file's timestamps ({@link System#nanoTime()}). */
    long t0Ns() { return t0Ns; }
}
