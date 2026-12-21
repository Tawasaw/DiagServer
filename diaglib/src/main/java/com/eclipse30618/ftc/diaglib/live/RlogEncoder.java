package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * One {@link MatchLog} as AdvantageKit's RLOG revision 2 ({@code RLOG-SPEC.md} in AdvantageKit; the same
 * bytes as AdvantageKit's {@code RLOGEncoder}): a cycle is a timestamp message (type 0, the time in seconds as
 * a double) followed by the fields that changed (type 2: key ID, value length, value), each key defined once
 * (type 1: key ID, key, type name) in the cycle where it first has a value. All big-endian; lengths and key
 * IDs are 16-bit (AdvantageScope reads them as signed, so at most 32767).
 *
 * <p>Times are the log's own clock: seconds since it opened, the file's microseconds / 1e6, so a live trace
 * and the downloaded file line up. Values are WPILOG's: {@code double}, {@code boolean}, {@code int64},
 * {@code string}, {@code struct:Pose2d} (three little-endian doubles, WPILib's struct layout) and
 * {@code struct:Pose2d[]} (those back to back, at most {@link #MAX_POSES}) with the schemas as
 * {@code /.schema/struct:*} fields of type {@code structschema}, as AdvantageKit sends them.
 *
 * <p>The keys are the file's: every channel, {@code /Events} (each event as its own cycle at its own time),
 * {@code /Metadata/*}, and {@code /DriverStation/Enabled}, {@code /DriverStation/Autonomous},
 * {@code /DriverStation/AllianceStation} and {@code /SystemStats/EpochTimeMicros} (once a second).
 *
 * <p>Not thread-safe: the hub's thread is its only user. Values are read from the channels' latest values;
 * the robot loop does nothing for it.
 */
final class RlogEncoder {
    static final byte REVISION = 2;
    static final byte TIMESTAMP = 0, KEY = 1, FIELD = 2;
    /** AdvantageScope reads lengths and key IDs as signed 16-bit numbers. */
    static final int MAX_BYTES = Short.MAX_VALUE, MAX_KEYS = Short.MAX_VALUE + 1;
    /** The most poses of a {@code struct:Pose2d[]} that fit in one value (24 bytes each). */
    static final int MAX_POSES = MAX_BYTES / 24;
    static final String SCHEMA_TYPE = "structschema", SCHEMA_PREFIX = "/.schema/struct:";
    static final long EPOCH_EVERY_NS = 1_000_000_000L;
    /** Events kept for the next cycle; more are dropped (and counted). */
    static final int MAX_EVENTS = 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final MatchLog log;
    private final List<Field> fields = new ArrayList<>();       // sampled every cycle, in this order
    private final List<Field> keyed = new ArrayList<>();        // the fields with a key ID, in ID order
    private final Field events = new Field(MatchLog.EVENTS, "string");
    private final List<Event> pending = new ArrayList<>();
    private final byte[] scratch = new byte[MAX_BYTES];
    private final Bytes out = new Bytes();
    private int channelsSeen;
    private boolean posesSeen;
    private double lastTimestamp;
    private long eventsDropped;

    RlogEncoder(MatchLog log) {
        this.log = log;
        for (Map.Entry<String, String> e : log.info().values().entrySet()) {
            fields.add(new Constant("/Metadata/" + e.getKey(), "string", utf8(e.getValue())));
        }
        fields.add(new Field(MatchLog.ENABLED, "boolean") {
            @Override int sample(byte[] s, long now) {
                s[0] = (byte) (RlogEncoder.this.log.isEnabled() ? 1 : 0);
                return 1;
            }
        });
        Boolean auto = log.autonomous();
        if (auto != null) fields.add(new Constant(MatchLog.AUTONOMOUS, "boolean", new byte[] {(byte) (auto ? 1 : 0)}));
        int station = log.allianceStation();
        if (station > 0) fields.add(new Constant(MatchLog.ALLIANCE_STATION, "int64", int64(station)));
        fields.add(new Field(MatchLog.EPOCH_TIME, "int64") {
            private boolean sampled;
            private long at, micros;

            @Override int sample(byte[] s, long now) {
                if (!sampled || now - at >= EPOCH_EVERY_NS) {
                    sampled = true;
                    at = now;
                    micros = System.currentTimeMillis() * 1000L;
                }
                putLong(s, 0, micros);
                return 8;
            }
        });
    }

    private static final class Event {
        final long micros;
        final String text;

        Event(long micros, String text) {
            this.micros = micros;
            this.text = text;
        }
    }

    MatchLog log() { return log; }

    /** Events the encoder could not keep (more than {@link #MAX_EVENTS} between two cycles). */
    long eventsDropped() { return eventsDropped; }

    /** Follows the log's channel list (it only grows): a channel declared since the last cycle joins this one. */
    private void channels(List<MatchLog.Channel> list) {
        for (; channelsSeen < list.size(); channelsSeen++) {
            MatchLog.Channel c = list.get(channelsSeen);
            boolean pose = MatchLog.POSE_TYPE.equals(c.type()) || MatchLog.POSES_TYPE.equals(c.type());
            if (pose && !posesSeen) {
                posesSeen = true;                                       // the schemas first, nested types first
                fields.add(new Constant(SCHEMA_PREFIX + "Translation2d", SCHEMA_TYPE, utf8("double x;double y")));
                fields.add(new Constant(SCHEMA_PREFIX + "Rotation2d", SCHEMA_TYPE, utf8("double value")));
                fields.add(new Constant(SCHEMA_PREFIX + "Pose2d", SCHEMA_TYPE,
                        utf8("Translation2d translation;Rotation2d rotation")));
            }
            fields.add(field(c));
        }
    }

    /** An event on {@code /Events} to send with the next cycle, at its own time. */
    void event(long micros, String text) {
        if (pending.size() >= MAX_EVENTS) {
            eventsDropped++;
            return;
        }
        pending.add(new Event(micros, text == null ? "" : text));
    }

    boolean hasEvents() { return !pending.isEmpty(); }

    /** Forgets the events not sent yet (nobody is connected). */
    void discardEvents() { pending.clear(); }

    /**
     * One frame body: a cycle per pending event (its time, {@code /Events}), then the cycle at {@code nowNanos}
     * with every field whose value changed since the last cycle (and the keys seen for the first time). A
     * channel declared since the last cycle is in it once it has a value.
     */
    byte[] cycle(long nowNanos) {
        out.reset();
        for (Event e : pending) {
            timestamp(e.micros / 1e6);
            byte[] text = utf8(e.text);
            if (events.id >= 0 || assign(events)) value(events, text, text.length);
        }
        pending.clear();
        channels(log.channels());
        lastTimestamp = log.micros(nowNanos) / 1e6;
        timestamp(lastTimestamp);
        for (Field f : fields) {
            int n;
            try {
                n = f.sample(scratch, nowNanos);
            } catch (RuntimeException e) {
                continue;                                              // a tunable getter that failed: no value
            }
            if (n < 0 || f.id == -2) continue;
            if (f.last != null && f.last.length == n && same(f.last, scratch, n)) continue;
            f.last = Arrays.copyOf(scratch, n);
            if (f.id >= 0 || assign(f)) value(f, f.last, n);
        }
        return out.toArray();
    }

    /**
     * What a new client needs first (AdvantageKit's "newcomer data"): the revision, the last cycle's time,
     * every key, and every field's last value, except that no old event is repeated on {@code /Events}.
     */
    byte[] newcomer() {
        out.reset();
        out.put(REVISION);
        state();
        return out.toArray();
    }

    /** The same without the revision: brings a client that missed cycles up to date. */
    byte[] resync() {
        out.reset();
        state();
        return out.toArray();
    }

    private void state() {
        timestamp(lastTimestamp);
        for (Field f : keyed) key(f);
        for (Field f : keyed) if (f != events && f.last != null) value(f, f.last, f.last.length);
    }

    // ---- Messages --------------------------------------------------------------------------------------

    private boolean assign(Field f) {
        if (keyed.size() >= MAX_KEYS) {
            f.id = -2;                                                 // never sent
            return false;
        }
        f.id = keyed.size();
        keyed.add(f);
        key(f);
        return true;
    }

    private void timestamp(double seconds) {
        out.put(TIMESTAMP);
        out.putLong(Double.doubleToLongBits(seconds));
    }

    private void key(Field f) {
        byte[] k = utf8(f.key), t = utf8(f.type);
        out.put(KEY);
        out.putShort(f.id);
        out.putShort(k.length);
        out.put(k, k.length);
        out.putShort(t.length);
        out.put(t, t.length);
    }

    private void value(Field f, byte[] v, int n) {
        out.put(FIELD);
        out.putShort(f.id);
        out.putShort(n);
        out.put(v, n);
    }

    // ---- Fields ----------------------------------------------------------------------------------------

    /** One key: its type name and the last value sent. */
    static class Field {
        final String key, type;
        int id = -1;                                                   // -1: no key yet; -2: too many keys
        byte[] last;

        Field(String key, String type) {
            this.key = key;
            this.type = type;
        }

        /** Writes the value now into {@code s} and returns its length, or -1 when there is none. */
        int sample(byte[] s, long now) {
            return -1;
        }
    }

    private static final class Constant extends Field {
        final byte[] value;

        Constant(String key, String type, byte[] value) {
            super(key, type);
            this.value = value;
        }

        @Override int sample(byte[] s, long now) {
            System.arraycopy(value, 0, s, 0, value.length);
            return value.length;
        }
    }

    private static Field field(final MatchLog.Channel c) {
        if (c instanceof MatchLog.Tunable) {
            final MatchLog.Tunable t = (MatchLog.Tunable) c;
            return new Field(c.name(), "double") {
                @Override int sample(byte[] s, long now) {
                    if (!t.hasValue()) return -1;                       // a command before its first SET
                    putLong(s, 0, Double.doubleToLongBits(t.get()));
                    return 8;
                }
            };
        }
        if (c instanceof MatchLog.Number) {
            final MatchLog.Number d = (MatchLog.Number) c;
            return new Field(c.name(), "double") {
                @Override int sample(byte[] s, long now) {
                    if (!d.hasValue()) return -1;
                    putLong(s, 0, Double.doubleToLongBits(d.get()));
                    return 8;
                }
            };
        }
        if (c instanceof MatchLog.Flag) {
            final MatchLog.Flag b = (MatchLog.Flag) c;
            return new Field(c.name(), "boolean") {
                @Override int sample(byte[] s, long now) {
                    if (!b.hasValue()) return -1;
                    s[0] = (byte) (b.get() ? 1 : 0);
                    return 1;
                }
            };
        }
        if (c instanceof MatchLog.Int) {
            final MatchLog.Int i = (MatchLog.Int) c;
            return new Field(c.name(), "int64") {
                @Override int sample(byte[] s, long now) {
                    if (!i.hasValue()) return -1;
                    putLong(s, 0, i.get());
                    return 8;
                }
            };
        }
        if (c instanceof MatchLog.Pose) {
            final MatchLog.Pose p = (MatchLog.Pose) c;
            return new Field(c.name(), MatchLog.POSE_TYPE) {
                @Override int sample(byte[] s, long now) {
                    if (!p.hasValue()) return -1;
                    putLongLE(s, 0, Double.doubleToLongBits(p.x()));      // struct values are little-endian
                    putLongLE(s, 8, Double.doubleToLongBits(p.y()));
                    putLongLE(s, 16, Double.doubleToLongBits(p.heading()));
                    return 24;
                }
            };
        }
        if (c instanceof MatchLog.Poses) {
            final MatchLog.Poses p = (MatchLog.Poses) c;
            return new Field(c.name(), MatchLog.POSES_TYPE) {
                private double[] v = new double[3 * 16];

                @Override int sample(byte[] s, long now) {
                    int n = p.copyLatest(v);
                    if (n < 0) return -1;
                    if (3 * n > v.length) {
                        v = new double[3 * n];
                        n = p.copyLatest(v);                            // it may have changed meanwhile
                        if (3 * n > v.length) n = v.length / 3;
                    }
                    n = Math.min(n, MAX_POSES);                         // RLOG's length limit: whole poses only
                    for (int i = 0; i < 3 * n; i++) putLongLE(s, 8 * i, Double.doubleToLongBits(v[i]));
                    return 24 * n;
                }
            };
        }
        if (c instanceof MatchLog.Text) {
            final MatchLog.Text t = (MatchLog.Text) c;
            return new Field(c.name(), "string") {
                private String text;
                private byte[] bytes;

                @Override int sample(byte[] s, long now) {
                    String v = t.get();
                    if (v == null) return -1;
                    if (bytes == null || (v != text && !v.equals(text))) {    // an enum's name() is the same String
                        text = v;
                        bytes = utf8(v);
                    }
                    System.arraycopy(bytes, 0, s, 0, bytes.length);
                    return bytes.length;
                }
            };
        }
        return new Field(c.name(), "string") {                          // any other kind: its text
            @Override int sample(byte[] s, long now) {
                if (!c.hasValue()) return -1;
                byte[] b = utf8(c.latestText());
                System.arraycopy(b, 0, s, 0, b.length);
                return b.length;
            }
        };
    }

    // ---- Bytes -----------------------------------------------------------------------------------------

    /** UTF-8, cut to at most {@link #MAX_BYTES} bytes at a character boundary. */
    static byte[] utf8(String s) {
        byte[] b = (s == null ? "" : s).getBytes(UTF8);
        if (b.length <= MAX_BYTES) return b;
        int n = MAX_BYTES;
        while (n > 0 && (b[n] & 0xC0) == 0x80) n--;                     // b[n] starts the first character left out
        return Arrays.copyOf(b, n);
    }

    static byte[] int64(long v) {
        byte[] b = new byte[8];
        putLong(b, 0, v);
        return b;
    }

    static void putLong(byte[] b, int at, long v) {
        for (int i = 7; i >= 0; i--, v >>>= 8) b[at + i] = (byte) v;
    }

    static void putLongLE(byte[] b, int at, long v) {
        for (int i = 0; i < 8; i++, v >>>= 8) b[at + i] = (byte) v;
    }

    private static boolean same(byte[] a, byte[] b, int n) {
        for (int i = 0; i < n; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** {@code body} with its 4-byte big-endian length in front: one network frame. */
    static byte[] frame(byte[] body) {
        byte[] f = new byte[4 + body.length];
        int n = body.length;
        f[0] = (byte) (n >>> 24);
        f[1] = (byte) (n >>> 16);
        f[2] = (byte) (n >>> 8);
        f[3] = (byte) n;
        System.arraycopy(body, 0, f, 4, n);
        return f;
    }

    /** A growable big-endian byte buffer. */
    private static final class Bytes {
        private byte[] b = new byte[4096];
        private int n;

        void reset() { n = 0; }

        void put(byte v) {
            room(1);
            b[n++] = v;
        }

        void putShort(int v) {
            room(2);
            b[n++] = (byte) (v >>> 8);
            b[n++] = (byte) v;
        }

        void putLong(long v) {
            room(8);
            RlogEncoder.putLong(b, n, v);
            n += 8;
        }

        void put(byte[] v, int len) {
            room(len);
            System.arraycopy(v, 0, b, n, len);
            n += len;
        }

        byte[] toArray() { return Arrays.copyOf(b, n); }

        private void room(int more) {
            if (n + more > b.length) b = Arrays.copyOf(b, Math.max(2 * b.length, n + more));
        }
    }
}
