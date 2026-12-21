package com.eclipse30618.ftc.diaglib.log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads a WPILOG for tests, written from the spec (wpiutil datalog.adoc), independent of the writer. Public for the live tests. */
public final class WpiLogTestReader {
    public static final class Entry {
        public final int id;
        public final String name, type;
        /** The latest: from the start record, then from each set-metadata record. */
        public String metadata;
        /** How many set-metadata records changed it after the start. */
        public int metadataChanges;
        boolean finished;

        Entry(int id, String name, String type, String metadata) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.metadata = metadata;
        }
    }

    public static final class Record {
        public final Entry entry;
        public final long time;
        public final byte[] payload;

        Record(Entry entry, long time, byte[] payload) {
            this.entry = entry;
            this.time = time;
            this.payload = payload;
        }

        ByteBuffer le() { return ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN); }
        public double asDouble() { return le().getDouble(); }
        public double asDouble(int index) { return le().getDouble(8 * index); }
        public long asLong() { return le().getLong(); }
        public boolean asBoolean() { return payload[0] != 0; }
        public String asString() { return new String(payload, StandardCharsets.UTF_8); }
    }

    public int version;
    public String header;
    public boolean truncated;
    public final Map<String, Entry> entries = new LinkedHashMap<>();
    public final List<Record> records = new ArrayList<>();

    public WpiLogTestReader(Path path) throws java.io.IOException {
        this(Files.readAllBytes(path));
    }

    public WpiLogTestReader(byte[] d) {
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        if (!new String(d, 0, 6, StandardCharsets.US_ASCII).equals("WPILOG")) throw new IllegalStateException("not WPILOG");
        version = b.getShort(6) & 0xffff;
        int hlen = b.getInt(8);
        header = new String(d, 12, hlen, StandardCharsets.UTF_8);
        int pos = 12 + hlen;
        Map<Integer, Entry> byId = new HashMap<>();
        while (pos < d.length) {
            int bits = d[pos] & 0xff;
            int il = (bits & 3) + 1, sl = ((bits >> 2) & 3) + 1, tl = ((bits >> 4) & 7) + 1;
            if (pos + 1 + il + sl + tl > d.length) { truncated = true; break; }
            long id = le(d, pos + 1, il), size = le(d, pos + 1 + il, sl), time = le(d, pos + 1 + il + sl, tl);
            int start = pos + 1 + il + sl + tl;
            if (start + size > d.length) { truncated = true; break; }
            byte[] payload = Arrays.copyOfRange(d, start, (int) (start + size));
            pos = (int) (start + size);
            if (id == 0) {
                ByteBuffer p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                int kind = payload[0], target = p.getInt(1);
                if (kind == 0) {
                    int at = 5;
                    String[] parts = new String[3];
                    for (int k = 0; k < 3; k++) {
                        int n = p.getInt(at);
                        parts[k] = new String(payload, at + 4, n, StandardCharsets.UTF_8);
                        at += 4 + n;
                    }
                    if (byId.containsKey(target)) throw new IllegalStateException("id started twice: " + target);
                    Entry e = new Entry(target, parts[0], parts[1], parts[2]);
                    byId.put(target, e);
                    entries.put(e.name, e);
                } else if (kind == 1) {
                    byId.get(target).finished = true;
                } else if (kind == 2) {
                    Entry e = byId.get(target);
                    if (e == null) throw new IllegalStateException("metadata for an entry never started: " + target);
                    e.metadata = new String(payload, 9, p.getInt(5), StandardCharsets.UTF_8);
                    e.metadataChanges++;
                }
                continue;
            }
            Entry e = byId.get((int) id);
            if (e == null) throw new IllegalStateException("record for an entry never started: " + id);
            records.add(new Record(e, time, payload));
        }
    }

    private static long le(byte[] d, int at, int n) {
        long v = 0;
        for (int k = n - 1; k >= 0; k--) v = (v << 8) | (d[at + k] & 0xff);
        return v;
    }

    public List<Record> named(String name) {
        List<Record> out = new ArrayList<>();
        for (Record r : records) if (r.entry.name.equals(name)) out.add(r);
        return out;
    }

    public Record only(String name) {
        List<Record> r = named(name);
        if (r.size() != 1) throw new AssertionError(name + ": " + r.size() + " records");
        return r.get(0);
    }
}
