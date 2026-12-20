package com.eclipse30618.ftc.diaglib.live;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AdvantageScope's RLOG client, ported for tests: the framing of its main process ({@code src/main/electron/
 * main.ts}, "live-rlog-start": a 4-byte big-endian length, then that many bytes; empty frames are skipped)
 * and {@code src/hub/dataSources/rlog/RLOGDecoder.ts} ({@code decode} with {@code isFile = false}, revision 2),
 * plus {@code src/shared/log/Log.ts} {@code putRaw}'s schema rule (a key matching {@code .schema/struct:<T>}
 * registers struct {@code T}).
 *
 * <p>Stricter than AdvantageScope where it would silently misread: a field for an undefined key ID, a value or
 * key running past the end of its frame, a negative length, a wrong-length boolean/int64/double, or an unknown
 * message type fail the test instead.
 */
final class RlogTestDecoder {
    static final Pattern SCHEMA = Pattern.compile("(?:^|/)\\.schema/(.*)");

    /** One decoded field value. */
    static final class Value {
        final String key, type;
        final double timestamp;
        /** Boolean, Long (int64), Double, String, or byte[] (structs, schemas, anything else). */
        final Object value;

        Value(String key, String type, double timestamp, Object value) {
            this.key = key;
            this.type = type;
            this.timestamp = timestamp;
            this.value = value;
        }

        @Override public String toString() {
            return key + "@" + timestamp + "=" + (value instanceof byte[] ? Arrays.toString((byte[]) value) : value);
        }
    }

    Integer revision;
    final Map<Integer, String> keyIds = new HashMap<>();
    final Map<Integer, String> keyTypes = new HashMap<>();
    final Map<String, String> typesByKey = new LinkedHashMap<>();
    /** Struct schemas by type name ("Pose2d" to its text), as Log.putRaw registers them. */
    final Map<String, String> schemas = new LinkedHashMap<>();
    final List<Value> values = new ArrayList<>();
    final List<Double> cycles = new ArrayList<>();
    int frames, emptyFrames;
    private byte[] pending = new byte[0];

    // ---- main.ts: the stream into frames ---------------------------------------------------------------

    /** Bytes from the socket, in any pieces. */
    void feed(byte[] bytes, int length) {
        byte[] all = Arrays.copyOf(pending, pending.length + length);
        System.arraycopy(bytes, 0, all, pending.length, length);
        pending = all;
        while (pending.length >= 4) {
            int expected = ByteBuffer.wrap(pending).getInt(0) + 4;
            if (pending.length < expected) break;
            byte[] single = Arrays.copyOfRange(pending, 4, expected);
            pending = Arrays.copyOfRange(pending, expected, pending.length);
            if (single.length > 0) {
                frames++;
                decode(single);
            } else {
                emptyFrames++;
            }
        }
    }

    void feed(byte[] bytes) {
        feed(bytes, bytes.length);
    }

    /** Bytes received but not yet a whole frame. */
    int leftover() { return pending.length; }

    // ---- RLOGDecoder.ts --------------------------------------------------------------------------------

    /** One frame's bytes. */
    void decode(byte[] data) {
        ByteBuffer buf = ByteBuffer.wrap(data);                        // DataView: big-endian
        int offset = 0;
        try {
            if (revision == null) {
                revision = data[offset++] & 0xff;
                if (revision != 1 && revision != 2) throw new AssertionError("unsupported revision " + revision);
                if (revision != 2) throw new AssertionError("this port decodes R2 only");
            }
            if (data[offset] != 0) throw new AssertionError("a frame must start with a timestamp, not " + data[offset]);
            offset++;                                                  // "Skip second byte (timestamp)"
            while (true) {
                if (offset >= data.length) break;
                double timestamp = buf.getDouble(offset);
                offset += 8;
                if (timestamp < 0) timestamp = 0;
                cycles.add(timestamp);
                boolean nextCycle = false;
                while (!nextCycle) {
                    if (offset >= data.length) break;
                    int type = data[offset++];
                    switch (type) {
                        case 0:
                            nextCycle = true;
                            break;
                        case 1: {
                            int id = buf.getShort(offset);
                            int keyLength = length(buf.getShort(offset + 2));
                            offset += 4;
                            String key = utf8(data, offset, keyLength);
                            offset += keyLength;
                            int typeLength = length(buf.getShort(offset));
                            offset += 2;
                            String keyType = utf8(data, offset, typeLength);
                            offset += typeLength;
                            keyIds.put(id, key);
                            keyTypes.put(id, keyType);
                            typesByKey.put(key, keyType);
                            break;
                        }
                        case 2: {
                            int id = buf.getShort(offset);
                            offset += 2;
                            String key = keyIds.get(id);
                            if (key == null) throw new AssertionError("field for undefined key ID " + id);
                            int valueLength = length(buf.getShort(offset));
                            offset += 2;
                            if (offset + valueLength > data.length) throw new AssertionError("value past the frame: " + key);
                            byte[] value = Arrays.copyOfRange(data, offset, offset + valueLength);
                            put(key, keyTypes.get(id), timestamp, value, buf, offset);
                            offset += valueLength;
                            break;
                        }
                        default:
                            throw new AssertionError("unknown message type " + type + " at byte " + (offset - 1));
                    }
                }
            }
        } catch (IndexOutOfBoundsException e) {
            throw new AssertionError("frame ended inside a message (AdvantageScope would reconnect): " + e);
        }
    }

    private void put(String key, String type, double timestamp, byte[] value, ByteBuffer buf, int offset) {
        Object v;
        switch (type) {
            case "boolean":
                if (value.length != 1) throw new AssertionError("Not a boolean: " + key);
                v = value[0] != 0;
                break;
            case "int":
            case "int64":
                if (value.length != 8) throw new AssertionError("Not an integer: " + key);
                v = buf.getLong(offset);
                break;
            case "double":
                if (value.length != 8) throw new AssertionError("Not a double: " + key);
                v = buf.getDouble(offset);
                break;
            case "string":
                v = new String(value, StandardCharsets.UTF_8);
                break;
            default:
                v = value;                                             // struct:*, structschema, raw
                Matcher m = SCHEMA.matcher(key);
                if (m.find() && m.group(1).startsWith("struct:")) {
                    schemas.put(m.group(1).substring("struct:".length()), new String(value, StandardCharsets.UTF_8));
                }
                break;
        }
        values.add(new Value(key, type, timestamp, v));
    }

    private static int length(short n) {
        if (n < 0) throw new AssertionError("negative length " + n);
        return n;
    }

    private static String utf8(byte[] data, int from, int n) {
        if (from + n > data.length) throw new AssertionError("string past the frame");
        return new String(data, from, n, StandardCharsets.UTF_8);
    }

    // ---- Lookups ---------------------------------------------------------------------------------------

    List<Value> of(String key) {
        List<Value> out = new ArrayList<>();
        for (Value v : values) if (v.key.equals(key)) out.add(v);
        return out;
    }

    Value last(String key) {
        Value found = null;
        for (Value v : values) if (v.key.equals(key)) found = v;
        return found;
    }

    Object lastValue(String key) {
        Value v = last(key);
        return v == null ? null : v.value;
    }

    /** A struct:Pose2d value (Translation2d x, y; Rotation2d value), little-endian per WPILib's struct layout. */
    static double[] pose(Object raw) {
        ByteBuffer b = ByteBuffer.wrap((byte[]) raw).order(ByteOrder.LITTLE_ENDIAN);
        if (b.capacity() != 24) throw new AssertionError("Pose2d is 24 bytes, not " + b.capacity());
        return new double[] {b.getDouble(0), b.getDouble(8), b.getDouble(16)};
    }

    /** The key ID AdvantageScope would use for {@code key}, or -1. */
    int idOf(String key) {
        for (Map.Entry<Integer, String> e : keyIds.entrySet()) if (e.getValue().equals(key)) return e.getKey();
        return -1;
    }
}
