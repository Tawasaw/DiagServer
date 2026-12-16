package com.eclipse30618.ftc.diaglib;

import com.qualcomm.robotcore.hardware.HardwareMap;
import com.qualcomm.robotcore.util.RobotLog;
import org.firstinspires.ftc.robotcore.internal.system.AppUtil;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Single OpMode producer. Only the writer formats values or touches storage. */
public final class MatchCsvBus implements DiagBus {
    private static final int CAPACITY = 64;
    private static final byte TEXT = 1, INTEGER = 2, NUMBER = 3;

    private static final class Sample {
        long timeMs;
        final byte[] kind;
        final double[] numbers;
        final long[] integers;
        final String[] textOrFormat;

        Sample(int size) {
            kind = new byte[size];
            numbers = new double[size];
            integers = new long[size];
            textOrFormat = new String[size];
        }

        void clear() {
            Arrays.fill(kind, (byte) 0);
            Arrays.fill(textOrFormat, null);
        }
    }

    // Each sample belongs to exactly one queue, the producer, or the writer.
    private final ArrayBlockingQueue<Sample> free = new ArrayBlockingQueue<>(CAPACITY);
    private final ArrayBlockingQueue<Sample> ready = new ArrayBlockingQueue<>(CAPACITY);
    private final LiveDiagConfigRegistry config = new NoopDiagBus().config();
    private final DiagSchema schema;
    private final File directory;
    private volatile boolean closing;
    private volatile String error;
    private Thread writer;
    private long dropped;
    private int peak;
    private Sample current;

    // Most OpModes send the same names in the same order. Reuse those lookups.
    private final String[] names;
    private final int[] columns;
    private int position;

    public MatchCsvBus(HardwareMap map, String pathOrJson) {
        this(DiagSchema.fromConfig(map, pathOrJson), new File(AppUtil.FIRST_FOLDER, "match-logs"));
    }

    MatchCsvBus(DiagSchema schema, File directory) {
        this.schema = schema;
        this.directory = directory;
        names = new String[schema.getFields().size()];
        columns = new int[names.length];
        for (int i = 0; i < CAPACITY; i++) free.add(new Sample(schema.getFields().size()));
    }

    @Override public void start() {
        if (writer != null || closing) return;
        writer = new Thread(this::writeRun, "FTC match CSV");
        writer.setDaemon(true);
        writer.start();
    }

    @Override public boolean isEnabled() { return writer != null && !closing && error == null; }
    @Override public LiveDiagConfigRegistry config() { return config; }
    @Override public void begin() { tryBegin(); }

    /** Skip collecting fields altogether if storage has fallen behind. */
    public boolean tryBegin() {
        if (!isEnabled()) return false;
        if (current == null) current = free.poll();
        else current.clear(); // caller abandoned an unfinished row
        if (current == null) {
            dropped++;
            return false;
        }
        position = 0;
        current.timeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        return true;
    }

    private int column(String name) {
        if (current == null) return -1;
        int slot = position++;
        // Identity is a fast path for literals. Equal strings still resolve normally.
        if (slot < names.length && name != null && names[slot] == name) return columns[slot];
        Integer index = schema.indexOf(name);
        if (index != null) {
            if (slot < names.length) {
                names[slot] = name;
                columns[slot] = index;
            }
            return index;
        }
        if (schema.isStrict()) throw new IllegalArgumentException("Unknown diag field " + name);
        return -1;
    }

    @Override public void put(String name, String value) {
        int i = column(name);
        if (i < 0) return;
        current.kind[i] = value == null ? 0 : TEXT;
        current.textOrFormat[i] = value;
    }

    @Override public void put(String name, long value) {
        int i = column(name);
        if (i < 0) return;
        current.kind[i] = INTEGER;
        current.integers[i] = value;
    }

    /** Use the two-argument overload for fast, unrounded numeric CSV. */
    public void put(String name, double value) {
        int i = column(name);
        if (i < 0) return;
        current.kind[i] = Double.isNaN(value) ? 0 : NUMBER;
        current.numbers[i] = value;
        current.textOrFormat[i] = null;
    }

    @Override public void put(String name, double value, String format) {
        int i = column(name);
        if (i < 0) return;
        current.kind[i] = Double.isNaN(value) ? 0 : NUMBER;
        current.numbers[i] = value;
        current.textOrFormat[i] = format;
    }

    @Override public void publish() {
        if (current == null) return;
        if (isEnabled() && ready.offer(current)) {
            peak = Math.max(peak, ready.size());
        } else {
            dropped++;
            current.clear();
            free.offer(current);
        }
        current = null;
    }

    public long droppedSamples() { return dropped; }
    public int queueDepth() { return ready.size(); }
    public int peakQueueDepth() { return peak; }
    public String error() { return error; }

    @Override public void close() {
        current = null;
        closing = true;
    }

    // For host tests. Never wait for storage in an OpMode.
    boolean awaitClosed(long ms) throws InterruptedException {
        if (writer == null) return true;
        writer.join(ms);
        return !writer.isAlive();
    }

    private void writeRun() {
        try {
            if (!directory.mkdirs() && !directory.isDirectory()) throw new IOException("Cannot create " + directory);
            File pending = File.createTempFile("match-" + System.currentTimeMillis() + "-", ".part", directory);
            try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(pending), StandardCharsets.UTF_8))) {
                writeRows(out);
            }
            File csv = new File(directory, pending.getName().replace(".part", ".csv"));
            if (!pending.renameTo(csv)) throw new IOException("Cannot finalize " + pending);
            RobotLog.ii("MatchCsv", "Saved %s, dropped %d samples", csv, dropped);
        } catch (Exception e) {
            error = e.toString();
            RobotLog.ee("MatchCsv", e, "Match recording stopped");
        }
    }

    private void writeRows(BufferedWriter out) throws IOException, InterruptedException {
        StringBuilder row = new StringBuilder(512);
        row.append("capture_ms");
        for (SchemaField field : schema.getFields()) quote(row.append(','), field.name);
        out.write(row.toString());
        out.newLine();
        long lastFlush = System.nanoTime();
        while (!closing || !ready.isEmpty()) {
            Sample s = ready.poll(100, TimeUnit.MILLISECONDS);
            if (s != null) {
                row.setLength(0);
                row.append(s.timeMs);
                for (int i = 0; i < s.kind.length; i++) {
                    row.append(',');
                    switch (s.kind[i]) {
                        case TEXT: quote(row, s.textOrFormat[i]); break;
                        case INTEGER: row.append(s.integers[i]); break;
                        case NUMBER:
                            String format = s.textOrFormat[i];
                            if (format == null) row.append(s.numbers[i]);
                            else quote(row, String.format(Locale.US, format, s.numbers[i]));
                            break;
                    }
                }
                out.write(row.toString());
                out.newLine();
                s.clear();
                free.add(s);
            }
            if (System.nanoTime() - lastFlush >= 500_000_000L) {
                out.flush();
                lastFlush = System.nanoTime();
            }
        }
    }

    private static void quote(StringBuilder row, String value) {
        row.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') row.append('"');
            row.append(c);
        }
        row.append('"');
    }
}
