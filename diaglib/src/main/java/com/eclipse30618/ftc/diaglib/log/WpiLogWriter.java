package com.eclipse30618.ftc.diaglib.log;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;

/**
 * Writes the WPILOG format, version 1.0 (WPILib {@code wpiutil/doc/datalog.adoc}), the format AdvantageScope
 * reads. Plain Java 8, no dependencies.
 *
 * <p>A file is a 12-byte header plus a free-text "extra header", then records. Each record is one bit-field
 * byte, then the entry id, payload size and timestamp (microseconds), each little-endian in as few bytes as
 * they need, then the payload. Entry id 0 is the control entry: start, finish and set-metadata records.
 *
 * <p>Not thread-safe: use it from one thread (diaglib's background writer). Buffer the stream yourself.
 */
public final class WpiLogWriter implements Closeable {
    public static final String BOOLEAN = "boolean", INT64 = "int64", FLOAT = "float", DOUBLE = "double",
            STRING = "string", RAW = "raw", BOOLEAN_ARRAY = "boolean[]", INT64_ARRAY = "int64[]",
            FLOAT_ARRAY = "float[]", DOUBLE_ARRAY = "double[]", STRING_ARRAY = "string[]",
            STRUCT_SCHEMA = "structschema";

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONTROL_START = 0, CONTROL_FINISH = 1, CONTROL_SET_METADATA = 2;

    private final OutputStream out;
    private byte[] buf = new byte[256];
    private int len;
    private int nextId = 1;

    /** Writes the file header now. {@code extraHeader} is free text (diaglib puts the run information there). */
    public WpiLogWriter(OutputStream out, String extraHeader) throws IOException {
        this.out = out;
        byte[] extra = bytes(extraHeader);
        reserve(12 + extra.length);
        put((byte) 'W'); put((byte) 'P'); put((byte) 'I'); put((byte) 'L'); put((byte) 'O'); put((byte) 'G');
        put((byte) 0x00); put((byte) 0x01);            // version 1.0 = 0x0100, little-endian
        putInt(extra.length);
        putBytes(extra);
        emit();
    }

    // ---- Control records ------------------------------------------------------------------------------

    /** Starts an entry and returns its id. {@code type} is a WPILOG type string ({@link #DOUBLE}, "struct:Pose2d", ...). */
    public int startEntry(String name, String type, String metadata, long timestampUs) throws IOException {
        int id = nextId++;
        byte[] n = bytes(name), t = bytes(type), m = bytes(metadata);
        header(0, 1 + 4 + 4 + n.length + 4 + t.length + 4 + m.length, timestampUs);
        put((byte) CONTROL_START);
        putInt(id);
        putInt(n.length); putBytes(n);
        putInt(t.length); putBytes(t);
        putInt(m.length); putBytes(m);
        emit();
        return id;
    }

    public void finishEntry(int id, long timestampUs) throws IOException {
        header(0, 5, timestampUs);
        put((byte) CONTROL_FINISH);
        putInt(id);
        emit();
    }

    public void setMetadata(int id, String metadata, long timestampUs) throws IOException {
        byte[] m = bytes(metadata);
        header(0, 1 + 4 + 4 + m.length, timestampUs);
        put((byte) CONTROL_SET_METADATA);
        putInt(id);
        putInt(m.length); putBytes(m);
        emit();
    }

    /**
     * Declares a struct type once per file: entry {@code /.schema/struct:<name>} of type {@code structschema}
     * whose one record is the schema text (e.g. {@code "double x;double y"}). Declare nested types first.
     */
    public void addStructSchema(String structName, String schema, long timestampUs) throws IOException {
        int id = startEntry("/.schema/struct:" + structName, STRUCT_SCHEMA, "", timestampUs);
        appendRaw(id, bytes(schema), timestampUs);
    }

    // ---- Data records ---------------------------------------------------------------------------------

    public void appendBoolean(int id, boolean v, long timestampUs) throws IOException {
        header(id, 1, timestampUs);
        put((byte) (v ? 1 : 0));
        emit();
    }

    public void appendInt64(int id, long v, long timestampUs) throws IOException {
        header(id, 8, timestampUs);
        putLong(v);
        emit();
    }

    public void appendFloat(int id, float v, long timestampUs) throws IOException {
        header(id, 4, timestampUs);
        putInt(Float.floatToIntBits(v));
        emit();
    }

    public void appendDouble(int id, double v, long timestampUs) throws IOException {
        header(id, 8, timestampUs);
        putLong(Double.doubleToLongBits(v));
        emit();
    }

    /** {@code count} doubles back to back: a {@code double[]}, or a struct made only of doubles (Pose2d). */
    public void appendDoubles(int id, double[] v, int count, long timestampUs) throws IOException {
        header(id, 8 * count, timestampUs);
        for (int k = 0; k < count; k++) putLong(Double.doubleToLongBits(v[k]));
        emit();
    }

    public void appendString(int id, String v, long timestampUs) throws IOException {
        appendRaw(id, bytes(v), timestampUs);
    }

    public void appendRaw(int id, byte[] v, long timestampUs) throws IOException {
        header(id, v.length, timestampUs);
        putBytes(v);
        emit();
    }

    public void appendInt64Array(int id, long[] v, long timestampUs) throws IOException {
        header(id, 8 * v.length, timestampUs);
        for (long x : v) putLong(x);
        emit();
    }

    public void appendBooleanArray(int id, boolean[] v, long timestampUs) throws IOException {
        header(id, v.length, timestampUs);
        for (boolean x : v) put((byte) (x ? 1 : 0));
        emit();
    }

    /** Each string as a 4-byte length plus UTF-8, after a 4-byte count. */
    public void appendStringArray(int id, String[] v, long timestampUs) throws IOException {
        byte[][] each = new byte[v.length][];
        int size = 4;
        for (int k = 0; k < v.length; k++) {
            each[k] = bytes(v[k]);
            size += 4 + each[k].length;
        }
        header(id, size, timestampUs);
        putInt(v.length);
        for (byte[] b : each) {
            putInt(b.length);
            putBytes(b);
        }
        emit();
    }

    public void flush() throws IOException {
        out.flush();
    }

    @Override public void close() throws IOException {
        out.close();
    }

    // ---- Encoding -------------------------------------------------------------------------------------

    /** Starts a record: bit-field byte, then id, size and timestamp in the fewest bytes each needs. */
    private void header(int id, int size, long timestampUs) {
        if (timestampUs < 0) timestampUs = 0;
        int il = width(id & 0xffffffffL, 4), sl = width(size & 0xffffffffL, 4), tl = width(timestampUs, 8);
        reserve(1 + il + sl + tl + size);
        put((byte) ((il - 1) | ((sl - 1) << 2) | ((tl - 1) << 4)));
        putLe(id & 0xffffffffL, il);
        putLe(size & 0xffffffffL, sl);
        putLe(timestampUs, tl);
    }

    private static int width(long v, int max) {
        int n = 1;
        while (n < max && (v >>> (8 * n)) != 0) n++;
        return n;
    }

    private void reserve(int n) {
        len = 0;
        if (buf.length < n) buf = new byte[Math.max(n, buf.length * 2)];
    }

    private void put(byte b) {
        buf[len++] = b;
    }

    private void putLe(long v, int n) {
        for (int k = 0; k < n; k++) buf[len++] = (byte) (v >>> (8 * k));
    }

    private void putInt(int v) {
        putLe(v & 0xffffffffL, 4);
    }

    private void putLong(long v) {
        putLe(v, 8);
    }

    private void putBytes(byte[] b) {
        System.arraycopy(b, 0, buf, len, b.length);
        len += b.length;
    }

    private void emit() throws IOException {
        out.write(buf, 0, len);
        len = 0;
    }

    static byte[] bytes(String s) {
        return s == null ? new byte[0] : s.getBytes(UTF8);
    }
}
