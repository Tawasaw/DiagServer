package com.eclipse30618.ftc.diaglib.log;

import com.qualcomm.robotcore.eventloop.opmode.Autonomous;
import com.qualcomm.robotcore.eventloop.opmode.OpMode;
import com.qualcomm.robotcore.eventloop.opmode.OpModeManagerImpl;
import com.qualcomm.robotcore.eventloop.opmode.OpModeManagerNotifier;
import com.qualcomm.robotcore.eventloop.opmode.TeleOp;
import java.io.Closeable;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;
import org.firstinspires.ftc.robotcore.internal.opmode.OpModeMeta;
import org.firstinspires.ftc.robotcore.internal.opmode.RegisteredOpModes;
import org.firstinspires.ftc.robotcore.internal.system.AppUtil;

/**
 * One WPILOG file per run (INIT to STOP), written on a background thread. Open it at INIT, declare each
 * channel once, then call {@code set()} every loop:
 *
 * <pre>{@code
 * MatchLog log = MatchLog.open(this, RunInfo.of("RED", BuildInfo.ID));   // closes itself at STOP
 * MatchLog.Number target = log.number("/Turret/TargetDeg", "deg");
 * MatchLog.Flag ready    = log.flag("/Shot/Ready");
 * MatchLog.Pose pose     = log.pose("/Odometry/Robot");
 * MatchLog.Poses path    = log.poses("/Auto/Path");                     // a Pose2d[]: written when it changes
 * MatchLog.Tunable p     = log.tunable("/Shooter/P", "", 0, 1, () -> shooterP, v -> shooterP = v);
 * MatchLog.Command beat  = log.command("/Lab/Heartbeat", "", 0, 1e9, v -> lastBeat = v);   // sent again and again
 *
 * target.set(deg);
 * ready.set(aimed);
 * pose.setInches(x, y, headingRad);
 * path.setInches(xs, ys, headings, count);
 * log.event("Support", "pose reset in the audience-wall corner");
 * }</pre>
 *
 * <p><b>Declaring a channel is what logs it</b>: its name, type and unit go into the file, and the code holds a
 * handle, so a misspelt name is a compile error. Each {@code set()} costs about 1–2 µs on a Control Hub and
 * never waits; if the writer falls behind, values are dropped and counted ({@code /Logger/Dropped}).
 *
 * <p>Files go to {@code FIRST/diaglib/logs/yyyy_MM_dd__HH_mm_ss__<OpMode>.wpilog}. The file header holds the
 * run information as JSON; at STOP the log adds {@code /Logger/*} totals and a STOP event. Open the file in
 * AdvantageScope. Nothing here throws into robot code except declaring one name twice with different types.
 */
public final class MatchLog implements Closeable {
    public static final String VERSION = "1.0.0-dev";
    public static final String POSE_TYPE = "struct:Pose2d";
    /** A WPILib {@code Pose2d[]}: the Pose2d structs back to back, as WPILib and AdvantageKit log them. */
    public static final String POSES_TYPE = "struct:Pose2d[]";
    public static final double METERS_PER_INCH = 0.0254;
    public static final String PHASE = "/Robot/Phase", EVENTS = "/Events";
    /**
     * The AdvantageKit keys AdvantageScope reads (its {@code RobotState}): enabled time is shaded on graphs,
     * the alliance colours the field, the epoch time gives wall-clock time. Written by the log itself.
     */
    public static final String ENABLED = "/DriverStation/Enabled", AUTONOMOUS = "/DriverStation/Autonomous",
            ALLIANCE_STATION = "/DriverStation/AllianceStation", EPOCH_TIME = "/SystemStats/EpochTimeMicros";
    /**
     * The SDK's global warning and error (what the Driver Station shows), polled about once a second off the
     * robot loop. Declared at the first warning or error; "" once it clears. An OpMode crash is logged as an
     * error too ("User code threw an uncaught exception: ...").
     */
    public static final String SDK_WARNING = "/Robot/SdkWarning", SDK_ERROR = "/Robot/SdkError";
    static final long SDK_POLL_NS = 1_000_000_000L;
    /** The RunInfo key for the OpMode kind: {@code AUTONOMOUS} or {@code TELEOP} (detected when not given). */
    public static final String MODE = "mode";

    private final LogRing ring;
    private final String opModeName;
    private final RunInfo info;
    private final Map<String, Channel> byName = new LinkedHashMap<>();   // under itself
    private volatile List<Channel> channels = Collections.emptyList();   // copy-on-write for the live server
    private final List<Tunable> tunables = new ArrayList<>();             // under byName
    private volatile List<Command> commands = Collections.emptyList();   // copy-on-write, written under byName
    private final int eventsId;
    private final Text phase;
    private final int enabledId;
    private volatile boolean enabled;                                     // written under this
    private volatile boolean tuningAllowed;
    private volatile boolean closed;
    private volatile Listener listener;
    private boolean poseSchemaWritten;                                    // under byName
    private long events;                                                  // under byName
    @SuppressWarnings("unused") // held strongly: the SDK keeps listeners in a WeakReferenceSet
    private OpModeManagerNotifier.Notifications hooks;
    private final Object sdkLock = new Object();
    private String sdkWarning = "", sdkError = "";                        // under sdkLock: the last seen
    private Text sdkWarningText, sdkErrorText;                            // under sdkLock: declared when first needed
    private boolean sdkPolled, sdkMissing;                                // under sdkLock
    private long lastSdkPoll;                                             // under sdkLock

    /** Where the SDK status comes from (tests replace it). Both may return null for "none". */
    interface SdkStatus {
        String warning();

        String error();
    }

    /** The SDK's own: {@code RobotLog.getGlobalWarningMessage().message} and {@code RobotLog.getGlobalErrorMsg()}. */
    static final SdkStatus ROBOT_LOG = new SdkStatus() {
        @Override public String warning() {
            com.qualcomm.robotcore.util.RobotLog.GlobalWarningMessage m =
                    com.qualcomm.robotcore.util.RobotLog.getGlobalWarningMessage();
            return m == null ? null : m.message;
        }

        @Override public String error() {
            return com.qualcomm.robotcore.util.RobotLog.getGlobalErrorMsg();
        }
    };

    static volatile SdkStatus sdk = ROBOT_LOG;

    private static volatile MatchLog current;                             // the most recently opened, while open
    private static volatile Watcher watcher;
    private static final Set<File> recording = Collections.newSetFromMap(new ConcurrentHashMap<File, Boolean>());

    // ---- Live hooks (the live server) ------------------------------------------------------------------

    /**
     * Told what happens in one log, on the thread that made it happen (usually the robot loop). Each call must
     * return at once and never block or wait on I/O: hand the work to another thread. Exceptions are caught.
     */
    public interface Listener {
        /** An event was logged on {@code /Events}; {@code micros} is on the log's clock (see {@link #micros}). */
        void onEvent(MatchLog log, long micros, String text);

        /** A tunable's value changed and was logged (an accepted {@link Tunable#apply} or a {@link Tunable#sync}). */
        void onTune(MatchLog log, Tunable tunable, double value);

        /** {@code /Robot/Phase} changed. */
        void onPhase(MatchLog log, String phase);
    }

    /** Told when a log opens (it becomes {@link #current()}) and when it closes. Same rules as {@link Listener}. */
    public interface Watcher {
        void attached(MatchLog log);

        void detached(MatchLog log);
    }

    // ---- Opening ---------------------------------------------------------------------------------------

    /**
     * Opens a log for this OpMode in {@link #defaultFolder()}. The phase becomes RUN at START, and the log
     * closes itself after STOP (call {@link #close()} yourself if you want it closed sooner).
     */
    public static MatchLog open(OpMode opMode, RunInfo info) {
        OpModeManagerImpl manager = manager();
        MatchLog log = open(defaultFolder(), opModeName(opMode, manager), info, mode(opMode, manager));
        log.attach(opMode, manager);
        return log;
    }

    /**
     * Opens a log for whichever OpMode the SDK is running now, with the same hooks as
     * {@link #open(OpMode, RunInfo)}. Use it where {@code this} isn't the SDK's OpMode, e.g. NextFTC,
     * which runs your OpMode inside its own. Without a running OpMode it opens a log with no hooks;
     * then call {@link #close()} yourself.
     */
    public static MatchLog open(RunInfo info) {
        OpModeManagerImpl manager = manager();
        OpMode active = null;
        try {
            active = manager == null ? null : manager.getActiveOpMode();
        } catch (Throwable ignored) {
            // no SDK
        }
        if (active == null) return open(defaultFolder(), "OpMode", info);
        MatchLog log = open(defaultFolder(), opModeName(active, manager), info, mode(active, manager));
        log.attach(active, manager);
        return log;
    }

    /**
     * Opens a log in {@code folder}; no OpMode hooks (for tests and non-OpMode code). Call {@link #close()}.
     * {@code /DriverStation/Autonomous} is written only if {@code info} has {@link #MODE}.
     */
    public static MatchLog open(File folder, String opModeName, RunInfo info) {
        return open(folder, opModeName, info, null);
    }

    /** {@code detectedMode}: AUTONOMOUS, TELEOP or null; a {@link #MODE} in {@code info} wins. */
    private static MatchLog open(File folder, String opModeName, RunInfo info, String detectedMode) {
        long t0 = System.nanoTime();
        Date now = new Date();
        if (!folder.isDirectory()) folder.mkdirs();
        String stamp = new SimpleDateFormat("yyyy_MM_dd__HH_mm_ss", Locale.US).format(now);
        String base = stamp + "__" + safeFileName(opModeName);
        File file = new File(folder, base + ".wpilog");
        for (int n = 2; !claim(file); n++) file = new File(folder, base + "_" + n + ".wpilog");

        RunInfo header = RunInfo.empty()
                .with("diaglib", VERSION)
                .with("opMode", opModeName)
                .with("started", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(now));
        if (info != null) for (Map.Entry<String, String> e : info.values().entrySet()) header.with(e.getKey(), e.getValue());
        if (header.get(MODE) == null && detectedMode != null) header.with(MODE, detectedMode);
        MatchLog log = new MatchLog(new LogRing(file, header.toJson(), t0), opModeName, header);
        log.register();
        return log;
    }

    /**
     * Creates {@code f} if no file has that name, atomically: the writer thread opens it later, so two logs
     * opened in the same second must not both pick it. If storage fails, the writer reports it ({@link #error()}).
     */
    private static boolean claim(File f) {
        try {
            return f.createNewFile();
        } catch (java.io.IOException | SecurityException e) {
            return !f.exists();
        }
    }

    /** {@code /sdcard/FIRST/diaglib/logs} on the robot; a temporary folder elsewhere. */
    public static File defaultFolder() {
        try {
            // FIRST_FOLDER is /sdcard/FIRST; ROOT_FOLDER is /sdcard itself.
            return new File(AppUtil.FIRST_FOLDER, "diaglib/logs");
        } catch (Throwable e) {
            return new File(System.getProperty("java.io.tmpdir"), "diaglib/logs");
        }
    }

    private MatchLog(LogRing ring, String opModeName, RunInfo header) {
        this.ring = ring;
        this.opModeName = opModeName;
        this.info = header;
        long now = System.nanoTime();
        for (Map.Entry<String, String> e : header.values().entrySet()) {
            int id = ring.start("/Metadata/" + e.getKey(), WpiLogWriter.STRING, "");
            ring.putString(id, e.getValue(), now);
        }
        eventsId = ring.start(EVENTS, WpiLogWriter.STRING, meta("", Policy.ON_CHANGE));
        phase = text(PHASE);
        phase.set("INIT");

        // AdvantageKit's keys. Not channels (not in the live server's DESCRIBE): the log writes them itself.
        enabledId = ring.start(ENABLED, WpiLogWriter.BOOLEAN, meta("", Policy.ON_CHANGE));
        ring.putBoolean(enabledId, false, now);
        Boolean auto = autonomous(header.get(MODE));
        if (auto != null) ring.putBoolean(ring.start(AUTONOMOUS, WpiLogWriter.BOOLEAN, meta("", Policy.ON_CHANGE)), auto, now);
        int station = allianceStation(header.get("alliance"));
        if (station > 0) ring.putInt64(ring.start(ALLIANCE_STATION, WpiLogWriter.INT64, meta("", Policy.ON_CHANGE)), station, now);
        int epoch = ring.start(EPOCH_TIME, WpiLogWriter.INT64, meta("us", Policy.maxHz(1)));
        ring.putInt64(epoch, System.currentTimeMillis() * 1000L, now);
        ring.epochEverySecond(epoch);                                    // then from the writer thread: no loop cost
        ring.housekeeping(this::housekeeping);                           // SDK status and command timeouts, off the loop
    }

    private static final java.util.regex.Pattern ALLIANCE =
            java.util.regex.Pattern.compile("(?i)\\s*(red|blue)[\\s_-]*([1-3])?\\s*");

    /** True for AUTONOMOUS (or AUTO), false for TELEOP (or TELE), null for anything else. */
    static Boolean autonomous(String mode) {
        if (mode == null) return null;
        String m = mode.trim().toUpperCase(Locale.ROOT);
        if (m.equals("AUTONOMOUS") || m.equals("AUTO")) return Boolean.TRUE;
        if (m.equals("TELEOP") || m.equals("TELE")) return Boolean.FALSE;
        return null;
    }

    /**
     * AdvantageScope's station number: Red 1–3 are 1–3, Blue 1–3 are 4–6. "RED" is Red 1 and "BLUE" Blue 1;
     * "Red2", "blue 3", "RED_1" name a station. 0 when it isn't an alliance.
     */
    static int allianceStation(String alliance) {
        if (alliance == null) return 0;
        java.util.regex.Matcher m = ALLIANCE.matcher(alliance);
        if (!m.matches()) return 0;
        int n = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
        return m.group(1).equalsIgnoreCase("red") ? n : n + 3;
    }

    // ---- Declaring channels ----------------------------------------------------------------------------

    /** A number written every loop. */
    public Number number(String name, String unit) {
        return number(name, unit, Policy.EVERY_LOOP);
    }

    public Number number(String name, String unit, Policy policy) {
        synchronized (byName) {
            Channel c = existing(name, Number.class, unit);
            return c != null ? (Number) c : add(new Number(this, name, unit, policy));
        }
    }

    /** A true/false value written when it changes. */
    public Flag flag(String name) {
        return flag(name, Policy.ON_CHANGE);
    }

    public Flag flag(String name, Policy policy) {
        synchronized (byName) {
            Channel c = existing(name, Flag.class, "");
            return c != null ? (Flag) c : add(new Flag(this, name, policy));
        }
    }

    /** A whole number (a count, a step, a status code) written when it changes. */
    public Int integer(String name, String unit) {
        return integer(name, unit, Policy.ON_CHANGE);
    }

    public Int integer(String name, String unit, Policy policy) {
        synchronized (byName) {
            Channel c = existing(name, Int.class, unit);
            return c != null ? (Int) c : add(new Int(this, name, unit, policy));
        }
    }

    /** Text (a mode, a state name) written when it changes. */
    public Text text(String name) {
        return text(name, Policy.ON_CHANGE);
    }

    public Text text(String name, Policy policy) {
        synchronized (byName) {
            Channel c = existing(name, Text.class, "");
            return c != null ? (Text) c : add(new Text(this, name, policy));
        }
    }

    /** A field position as a WPILib {@code Pose2d} (meters, radians), written every loop. */
    public Pose pose(String name) {
        return pose(name, Policy.EVERY_LOOP);
    }

    public Pose pose(String name, Policy policy) {
        synchronized (byName) {
            Channel c = existing(name, Pose.class, "m");
            if (c != null) return (Pose) c;
            poseSchemas();
            return add(new Pose(this, name, policy));
        }
    }

    /**
     * Several field positions as a WPILib {@code Pose2d[]} (meters, radians): a planned path, the targets of
     * an Auto, the poses a camera sees. Written when the contents change.
     */
    public Poses poses(String name) {
        return poses(name, Policy.ON_CHANGE);
    }

    public Poses poses(String name, Policy policy) {
        synchronized (byName) {
            Channel c = existing(name, Poses.class, "m");
            if (c != null) return (Poses) c;
            poseSchemas();
            return add(new Poses(this, name, policy));
        }
    }

    /** The struct schemas a Pose2d needs, once per file (nested types first). Under byName. */
    private void poseSchemas() {
        if (poseSchemaWritten) return;
        ring.schema("Translation2d", "double x;double y");
        ring.schema("Rotation2d", "double value");
        ring.schema("Pose2d", "Translation2d translation;Rotation2d rotation");
        poseSchemaWritten = true;
    }

    /**
     * A number the live dashboard may change, within {@code [min, max]}. Its starting value and every change
     * are logged (each change also as a {@code Tune} event); the values at STOP go into the STOP event.
     * Changes are refused unless {@link #allowTuning(boolean)} is on (the live server turns it on).
     */
    public Tunable tunable(String name, String unit, double min, double max, DoubleSupplier getter, DoubleConsumer setter) {
        if (!(min <= max)) throw new IllegalArgumentException(name + ": min > max");
        synchronized (byName) {
            Channel c = existing(name, Tunable.class, unit);
            if (c != null) return (Tunable) c;
            Tunable t = add(new Tunable(this, name, unit, Policy.ON_CHANGE, min, max, getter, setter));
            tunables.add(t);
            double v = getter.getAsDouble();
            t.initial = v;
            t.record(v);
            return t;
        }
    }

    /**
     * A value the live dashboard sends again and again, such as a lab test's heartbeat or a jog speed: changed
     * with {@code SET} like a tunable (same limits and replies, read-only unless {@link #allowTuning(boolean)}),
     * but a {@code SET} is not logged as a change and not pushed to dashboards. Instead the log gets one
     * {@code "Command <name>: started"} event at the first {@code SET}, {@code "Command <name>: stopped"} once
     * none has come for 1 s (checked off the robot loop), and the value on channel {@code name} at most once a
     * second. {@code setter} runs on the live server's thread: make what it writes {@code volatile}.
     */
    public Command command(String name, String unit, double min, double max, DoubleConsumer setter) {
        if (!(min <= max)) throw new IllegalArgumentException(name + ": min > max");
        synchronized (byName) {
            Channel c = existing(name, Command.class, unit);
            if (c != null) return (Command) c;
            Command cmd = add(new Command(this, name, unit, min, max, setter));
            tunables.add(cmd);
            List<Command> list = new ArrayList<>(commands);
            list.add(cmd);
            commands = Collections.unmodifiableList(list);
            return cmd;
        }
    }

    private Channel existing(String name, Class<?> kind, String unit) {
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("empty channel name");
        Channel c = byName.get(name);
        if (c == null) return null;
        if (c.getClass() != kind) {
            throw new IllegalArgumentException(name + " is already a " + c.getClass().getSimpleName()
                    + ", not a " + kind.getSimpleName());
        }
        return c;
    }

    private <C extends Channel> C add(C c) {
        byName.put(c.name, c);
        channels = Collections.unmodifiableList(new ArrayList<>(byName.values()));
        return c;
    }

    static String meta(String unit, Policy policy) {
        return meta(unit, policy, -1);
    }

    /** The entry metadata JSON: unit, policy, and {@code decimals} unless it is negative (not set). */
    static String meta(String unit, Policy policy, int decimals) {
        StringBuilder b = new StringBuilder("{");
        RunInfo.quote(b, "unit").append(':');
        RunInfo.quote(b, unit == null ? "" : unit).append(',');
        RunInfo.quote(b, "policy").append(':');
        RunInfo.quote(b, policy.label);
        if (decimals >= 0) RunInfo.quote(b.append(','), "decimals").append(':').append(decimals);
        return b.append('}').toString();
    }

    /**
     * A number as diaglib writes it in event text (Tune events, the STOP summary): the shortest decimal that
     * is the same value, without float noise. A value that is exactly a {@code float} gets the shortest
     * decimal within that float's precision ({@code 0.05f} is {@code 0.05}, not 0.05000000074505806); one on
     * the REV Hub's 16.16 fixed-point grid (multiples of 1/65536, how PIDF gains come back) is snapped to
     * within half a step ({@code 0.0500030517578125} is {@code 0.05}, {@code 12.199996948242188} is
     * {@code 12.2}); any other double is its shortest round-trip form ({@code 0.012}, {@code 1/3} is
     * {@code 0.3333333333333333}). Whole numbers have no ".0" ({@code 4500}); {@code NaN}, {@code Infinity}
     * and {@code -Infinity} as in Java. Use it in your own events too. The file always keeps the exact value.
     */
    public static String format(double v) {
        if (Double.isNaN(v)) return "NaN";
        if (Double.isInfinite(v)) return v > 0 ? "Infinity" : "-Infinity";
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return Long.toString((long) v);
        double size = Math.abs(v), noise = 0;                          // 0: exactly this double
        if ((double) (float) v == v) noise = Math.ulp((float) v) / 2.0;   // a float: anything that rounds to it
        double steps = v * 65536;
        if (steps == Math.rint(steps)) noise = Math.max(noise, Math.min(0x1p-17, size * 1e-4));   // 16.16
        java.math.BigDecimal exact = new java.math.BigDecimal(v);
        for (int digits = 1; digits < 17; digits++) {
            java.math.BigDecimal r = exact.round(new java.math.MathContext(digits, java.math.RoundingMode.HALF_EVEN));
            if (Math.abs(r.doubleValue() - v) <= noise) return text(r);
        }
        return text(exact.round(new java.math.MathContext(17, java.math.RoundingMode.HALF_EVEN)));
    }

    /** Plain digits ("0.05", "0.0000123"), or an exponent for tiny values ("1.5E-8"). */
    private static String text(java.math.BigDecimal r) {
        java.math.BigDecimal d = r.stripTrailingZeros();
        return d.scale() <= 0 ? d.toPlainString() : d.toString();
    }

    // ---- Events, phase, tuning -------------------------------------------------------------------------

    /** Something that happened: {@code "tag: message"} on {@code /Events}, also copied to the SDK's RobotLog. */
    public void event(String tag, String message) {
        if (closed) return;
        String text = message == null || message.isEmpty() ? tag : tag + ": " + message;
        synchronized (byName) {
            events++;
        }
        long now = System.nanoTime();
        ring.putEvent(eventsId, text, now);
        Listener l = listener;
        if (l != null) {
            try {
                l.onEvent(this, micros(now), text);
            } catch (Throwable ignored) {
                // a listener never breaks logging
            }
        }
    }

    /** Sets {@code /Robot/Phase} (INIT and RUN are set for you when opened with an OpMode; STOP at close). */
    public void phase(String name) {
        String was = phase.get();
        phase.set(name);
        String now = phase.get();
        if (now.equals("RUN")) enabled(true);
        else if (now.equals("INIT") || now.equals("STOP")) enabled(false);
        Listener l = listener;
        if (l != null && !now.equals(was)) {
            try {
                l.onPhase(this, now);
            } catch (Throwable ignored) {
                // a listener never breaks logging
            }
        }
    }

    /** {@code /DriverStation/Enabled}: true from RUN to STOP (other phases in between keep it). */
    private synchronized void enabled(boolean on) {
        if (on == enabled || closed) return;
        enabled = on;
        ring.putBoolean(enabledId, on, System.nanoTime());
    }

    /** {@code /DriverStation/Enabled} now: false in INIT, true from RUN, false from STOP. */
    public boolean isEnabled() {
        return enabled;
    }

    /** {@code /DriverStation/Autonomous}: true for an Autonomous, false for a TeleOp, null when unknown (not logged). */
    public Boolean autonomous() {
        return autonomous(info.get(MODE));
    }

    /** {@code /DriverStation/AllianceStation}: Red 1–3 are 1–3, Blue 1–3 are 4–6; 0 when unknown (not logged). */
    public int allianceStation() {
        return allianceStation(info.get("alliance"));
    }

    /** {@code /Robot/Phase} now: INIT, RUN, STOP or a phase set with {@link #phase(String)}. */
    public String phaseName() {
        String p = phase.get();
        return p == null ? "" : p;
    }

    /** Whether {@link Tunable#apply} may change values. Off by default; the live server turns it on. */
    public void allowTuning(boolean allowed) {
        tuningAllowed = allowed;
    }

    public boolean tuningAllowed() {
        return tuningAllowed;
    }

    /**
     * Sets (or with null removes) this log's {@link Listener}. The live server sets it while it runs; one
     * listener per log.
     */
    public void listen(Listener l) {
        listener = l;
    }

    /** The log open most recently, or null once it has closed. The live server shows this one. */
    public static MatchLog current() {
        return current;
    }

    /**
     * Sets (or with null removes) the one {@link Watcher} told about every log that opens and closes. The
     * live server sets it while it runs. It is not told about a log already open: check {@link #current()}.
     */
    public static void watch(Watcher w) {
        watcher = w;
    }

    /** Whether some open log is still writing {@code file}. */
    public static boolean isRecording(File file) {
        return file != null && recording.contains(file.getAbsoluteFile());
    }

    /** {@link System#nanoTime()} when the log opened: time zero of the file's timestamps. */
    public long startNanos() {
        return ring.t0Ns();
    }

    /** A {@link System#nanoTime()} on the file's clock: microseconds since the log opened (never negative). */
    public long micros(long nanoTime) {
        return Math.max(0, (nanoTime - ring.t0Ns()) / 1000);
    }

    /** The run information in the file header (opMode, started, diaglib, alliance, build, ...); a copy. */
    public RunInfo info() {
        RunInfo copy = RunInfo.empty();
        for (Map.Entry<String, String> e : info.values().entrySet()) copy.with(e.getKey(), e.getValue());
        return copy;
    }

    // ---- Off the robot loop: SDK status, command timeouts ----------------------------------------------

    /** Run by the writer thread about every 100 ms while the log is open. */
    private void housekeeping() {
        housekeeping(System.nanoTime());
    }

    /** Ends the commands quiet for 1 s, and polls the SDK status about once a second. Package-private for tests. */
    void housekeeping(long nowNanos) {
        if (closed) return;
        for (Command c : commands) c.stopIfQuiet(nowNanos);
        boolean due;
        synchronized (sdkLock) {
            due = !sdkPolled || nowNanos - lastSdkPoll >= SDK_POLL_NS;
            if (due) lastSdkPoll = nowNanos;
        }
        if (due) pollSdk();
    }

    /** Reads the SDK's global warning and error and logs what changed. Never throws. */
    void pollSdk() {
        SdkStatus source = sdk;
        if (source == null || closed) return;
        String warning, error;
        synchronized (sdkLock) {
            if (sdkMissing) return;
            sdkPolled = true;
            try {
                warning = clean(source.warning());
                error = clean(source.error());
            } catch (LinkageError e) {
                sdkMissing = true;                   // no SDK (host tests): stop asking
                return;
            } catch (Throwable e) {
                return;                              // try again next time
            }
            if (!warning.equals(sdkWarning)) {
                sdkWarning = warning;
                if (sdkWarningText == null) sdkWarningText = text(SDK_WARNING);
                sdkWarningText.set(warning);
                if (warning.isEmpty()) event("SDK warning cleared", "");
                else event("SDK warning", warning);
            }
            sdkErrorChanged(error);
        }
    }

    /** Under sdkLock. */
    private void sdkErrorChanged(String error) {
        if (error.equals(sdkError)) return;
        sdkError = error;
        if (sdkErrorText == null) sdkErrorText = text(SDK_ERROR);
        sdkErrorText.set(error);
        if (!error.isEmpty()) event("SDK error", error);
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    /**
     * The uncaught exception that ended {@code opMode}, as the Driver Station words it, or null. SDK 11 keeps it
     * in the OpMode (OpModeInternal's {@code exception}) and doesn't make it the global error, so it is read here
     * at STOP. Never throws.
     */
    static String crash(Object opMode) {
        try {
            Class<?> internal = Class.forName("com.qualcomm.robotcore.eventloop.opmode.OpModeInternal");
            if (!internal.isInstance(opMode)) return null;
            for (String name : new String[] {"exception", "noClassDefFoundError"}) {
                java.lang.reflect.Field f = internal.getDeclaredField(name);
                f.setAccessible(true);
                Object t = f.get(opMode);
                if (t != null && !t.getClass().getName().endsWith("ForceStopException")) {
                    return "User code threw an uncaught exception: " + t;
                }
            }
        } catch (Throwable ignored) {
            // another SDK: no crash detection
        }
        return null;
    }

    /** At STOP from the SDK: a last SDK poll, then the crash (if any) as the SDK error. */
    private void stopped(OpMode opMode) {
        pollSdk();
        String crash = crash(opMode);
        if (crash != null && !closed) {
            synchronized (sdkLock) {
                sdkErrorChanged(crash);
            }
        }
    }

    private void register() {
        recording.add(file().getAbsoluteFile());
        current = this;
        Watcher w = watcher;
        if (w != null) {
            try {
                w.attached(this);
            } catch (Throwable ignored) {
                // a watcher never breaks logging
            }
        }
    }

    private void unregister() {
        if (current == this) current = null;
        Watcher w = watcher;
        if (w != null) {
            try {
                w.detached(this);
            } catch (Throwable ignored) {
                // a watcher never breaks logging
            }
        }
    }

    // ---- Status ----------------------------------------------------------------------------------------

    /** Every channel declared so far, in order (for the live server, docs and tests). */
    public List<Channel> channels() {
        return channels;
    }

    public List<Tunable> tunables() {
        synchronized (byName) {
            return Collections.unmodifiableList(new ArrayList<>(tunables));
        }
    }

    public String opModeName() { return opModeName; }
    public File file() { return ring.file(); }
    public boolean isOpen() { return !closed; }
    /** Values accepted into the ring (entry starts not counted). */
    public long values() { return ring.pushed(); }
    public long dropped() { return ring.dropped(); }
    public long queuePeak() { return ring.peakDepth(); }
    /** Null while healthy, else why the writer stopped (storage full, folder missing, ...). */
    public String error() { return ring.error(); }

    // ---- Closing ---------------------------------------------------------------------------------------

    /**
     * Writes the STOP summary ({@code /Logger/*} and a STOP event with the tunables' final values), then
     * saves and closes the file. Waits up to 2 s. Safe to call twice.
     */
    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            for (Command c : commands) c.stopNow();      // before STOP: their last values and "stopped"
            phase("STOP");
            long values = ring.pushed(), dropped = ring.dropped(), peak = ring.peakDepth();
            double costNs = ring.pushCostNs();
            long now = System.nanoTime();
            ring.putInt64(ring.start("/Logger/Values", WpiLogWriter.INT64, ""), values, now);
            ring.putInt64(ring.start("/Logger/Dropped", WpiLogWriter.INT64, ""), dropped, now);
            ring.putInt64(ring.start("/Logger/QueuePeak", WpiLogWriter.INT64, ""), peak, now);
            ring.putDouble(ring.start("/Logger/PushNs", WpiLogWriter.DOUBLE, meta("ns", Policy.ON_CHANGE)), costNs, now);
            StringBuilder summary = new StringBuilder()
                    .append(values).append(" values, ").append(dropped).append(" dropped, queue peak ").append(peak)
                    .append(", ").append(Math.round(costNs)).append(" ns per value");
            for (Tunable t : tunables()) {
                if (t instanceof Command) continue;     // a command's last value says nothing about the run
                String value;
                try {
                    value = format(t.get());
                } catch (RuntimeException e) {    // a robot getter must never stop the log from closing
                    value = "unreadable (" + e + ")";
                }
                summary.append("; ").append(t.name).append(" = ").append(value);
            }
            event("STOP", summary.toString());
            closed = true;
        }
        unregister();
        listener = null;
        ring.close();
        recording.remove(file().getAbsoluteFile());
    }

    // ---- OpMode hooks ----------------------------------------------------------------------------------

    private static OpModeManagerImpl manager() {
        try {
            return OpModeManagerImpl.getOpModeManagerOfActivity(AppUtil.getInstance().getActivity());
        } catch (Throwable e) {
            return null;
        }
    }

    private void attach(final OpMode opMode, OpModeManagerImpl manager) {
        if (manager == null) {
            event("Logger", "no OpMode manager: phase and close are up to the OpMode");
            return;
        }
        hooks = new OpModeManagerNotifier.Notifications() {
            @Override public void onOpModePreInit(OpMode op) {}

            @Override public void onOpModePreStart(OpMode op) {
                if (op == opMode && !closed) {
                    phase("RUN");
                    event("START", "");
                }
            }

            @Override public void onOpModePostStop(OpMode op) {
                if (op != opMode) return;
                stopped(op);
                close();
            }
        };
        try {
            manager.registerListener(hooks);
        } catch (Throwable e) {
            event("Logger", "could not hook the OpMode: " + e);
        }
    }

    static String opModeName(OpMode opMode, OpModeManagerImpl manager) {
        try {
            if (manager != null && manager.getActiveOpMode() == opMode) {
                String n = manager.getActiveOpModeName();
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Throwable ignored) {
            // fall through to the annotations
        }
        return nameFromAnnotations(opMode.getClass());
    }

    /**
     * AUTONOMOUS or TELEOP for the OpMode, else null. The SDK's registered metadata for the running OpMode
     * comes first (it is right even when NextFTC runs the code inside its own OpMode), then the class's
     * {@code @Autonomous} / {@code @TeleOp}.
     */
    static String mode(OpMode opMode, OpModeManagerImpl manager) {
        try {
            if (manager != null && manager.getActiveOpMode() == opMode) {
                OpModeMeta meta = RegisteredOpModes.getInstance().getOpModeMetadata(manager.getActiveOpModeName());
                if (meta != null && meta.flavor == OpModeMeta.Flavor.AUTONOMOUS) return "AUTONOMOUS";
                if (meta != null && meta.flavor == OpModeMeta.Flavor.TELEOP) return "TELEOP";
            }
        } catch (Throwable ignored) {
            // no SDK registry: the annotations
        }
        return opMode == null ? null : modeFromAnnotations(opMode.getClass());
    }

    static String modeFromAnnotations(Class<?> c) {
        if (c.getAnnotation(Autonomous.class) != null) return "AUTONOMOUS";
        if (c.getAnnotation(TeleOp.class) != null) return "TELEOP";
        return null;
    }

    /** The {@code @TeleOp} or {@code @Autonomous} name, else the class's simple name. */
    static String nameFromAnnotations(Class<?> c) {
        TeleOp t = c.getAnnotation(TeleOp.class);
        if (t != null && !t.name().isEmpty()) return t.name();
        Autonomous a = c.getAnnotation(Autonomous.class);
        if (a != null && !a.name().isEmpty()) return a.name();
        return c.getSimpleName();
    }

    static String safeFileName(String s) {
        String out = (s == null ? "" : s).trim().replaceAll("[^A-Za-z0-9._-]+", "_");
        return out.isEmpty() ? "OpMode" : out;
    }

    // ---- Channels --------------------------------------------------------------------------------------

    /** A declared channel. Subclasses hold the latest value for the live server. */
    public abstract static class Channel {
        /** The most {@code decimals(n)} accepts. */
        public static final int MAX_DECIMALS = 15;

        final MatchLog log;
        final int id;
        final String name, type, unit;
        final Policy policy;
        boolean written;
        private long lastWriteNs;
        private volatile int decimals = -1;

        Channel(MatchLog log, String name, String type, String unit, Policy policy) {
            this.log = log;
            this.name = name;
            this.type = type;
            this.unit = unit == null ? "" : unit;
            this.policy = policy;
            this.id = log.ring.start(name, type, meta(this.unit, policy));
        }

        public final String name() { return name; }
        /** The WPILOG type: double, boolean, int64, string, struct:Pose2d or struct:Pose2d[]. */
        public final String type() { return type; }
        public final String unit() { return unit; }
        public final Policy policy() { return policy; }

        /** The display precision set with {@code decimals(n)}, or -1 when none was set. */
        public final int decimals() { return decimals; }

        /**
         * A display hint: show this many digits after the decimal point. Goes into the entry's metadata and the
         * live DESCRIBE; values are logged in full either way. Clamped to [0, {@link #MAX_DECIMALS}].
         */
        final void setDecimals(int n) {
            int d = Math.max(0, Math.min(MAX_DECIMALS, n));
            synchronized (this) {
                if (d == decimals || log.closed) return;
                decimals = d;
                log.ring.metadata(id, meta(unit, policy, d));
            }
        }

        /** The first path part: "/Turret/TargetDeg" is in group "Turret". */
        public final String group() {
            int start = name.startsWith("/") ? 1 : 0, end = name.indexOf('/', start);
            return end < 0 ? "" : name.substring(start, end);
        }

        /** The latest value as text ("" before the first set). */
        public abstract String latestText();

        /** Whether there is a latest value (false before the first set). */
        public abstract boolean hasValue();

        /** When this set should be written: its timestamp, or -1 to skip. Called from the setting thread. */
        final long dueAt(boolean changed) {
            if (log.closed) return -1;
            if (policy.onChange && written && !changed) return -1;
            long now = System.nanoTime();
            if (policy.minIntervalNs > 0 && written && now - lastWriteNs < policy.minIntervalNs) return -1;
            written = true;
            lastWriteNs = now;
            return now;
        }

        @Override public String toString() {
            return name + " (" + type + (unit.isEmpty() ? "" : ", " + unit) + ", " + policy + ")";
        }
    }

    public static final class Number extends Channel {
        private volatile double latest = Double.NaN;
        private volatile boolean hasValue;
        private long lastBits;

        Number(MatchLog log, String name, String unit, Policy policy) {
            super(log, name, WpiLogWriter.DOUBLE, unit, policy);
        }

        public void set(double v) {
            latest = v;
            hasValue = true;
            long bits = Double.doubleToLongBits(v);
            long now = dueAt(bits != lastBits);
            if (now < 0) return;
            lastBits = bits;
            log.ring.putDouble(id, v, now);
        }

        public double get() { return latest; }
        @Override public boolean hasValue() { return hasValue; }
        @Override public String latestText() { return hasValue ? String.valueOf(latest) : ""; }

        /**
         * Show this many digits after the point (a display hint for dashboards: values are logged in full).
         * Call it right where the channel is declared: {@code log.number("/Pinpoint/YawScalar", "").decimals(6)}.
         */
        public Number decimals(int n) {
            setDecimals(n);
            return this;
        }
    }

    public static final class Flag extends Channel {
        private volatile int latest = -1;     // -1 before the first set
        private boolean last;

        Flag(MatchLog log, String name, Policy policy) {
            super(log, name, WpiLogWriter.BOOLEAN, "", policy);
        }

        public void set(boolean v) {
            latest = v ? 1 : 0;
            long now = dueAt(v != last);
            if (now < 0) return;
            last = v;
            log.ring.putBoolean(id, v, now);
        }

        public boolean get() { return latest == 1; }
        @Override public boolean hasValue() { return latest >= 0; }
        @Override public String latestText() { return latest < 0 ? "" : latest == 1 ? "true" : "false"; }
    }

    public static final class Int extends Channel {
        private volatile long latest;
        private volatile boolean hasValue;
        private long last;

        Int(MatchLog log, String name, String unit, Policy policy) {
            super(log, name, WpiLogWriter.INT64, unit, policy);
        }

        public void set(long v) {
            latest = v;
            hasValue = true;
            long now = dueAt(v != last);
            if (now < 0) return;
            last = v;
            log.ring.putInt64(id, v, now);
        }

        public long get() { return latest; }
        @Override public boolean hasValue() { return hasValue; }
        @Override public String latestText() { return hasValue ? String.valueOf(latest) : ""; }
    }

    public static final class Text extends Channel {
        private volatile String latest;
        private String last;

        Text(MatchLog log, String name, Policy policy) {
            super(log, name, WpiLogWriter.STRING, "", policy);
        }

        /** Null is logged as "". Pass an enum's {@code name()} for modes: same text, no new string. */
        public void set(String v) {
            if (v == null) v = "";
            latest = v;
            long now = dueAt(!v.equals(last));
            if (now < 0) return;
            last = v;
            log.ring.putString(id, v, now);
        }

        public String get() { return latest; }
        @Override public boolean hasValue() { return latest != null; }
        @Override public String latestText() { return latest == null ? "" : latest; }
    }

    /** A WPILib {@code Pose2d} struct: x and y in meters, heading in radians (counter-clockwise). */
    public static final class Pose extends Channel {
        private volatile double x = Double.NaN, y = Double.NaN, heading = Double.NaN;
        private double lx = Double.NaN, ly = Double.NaN, lh = Double.NaN;

        Pose(MatchLog log, String name, Policy policy) {
            super(log, name, POSE_TYPE, "m", policy);
        }

        public void set(double xMeters, double yMeters, double headingRad) {
            x = xMeters;
            y = yMeters;
            heading = headingRad;
            boolean changed = Double.doubleToLongBits(xMeters) != Double.doubleToLongBits(lx)
                    || Double.doubleToLongBits(yMeters) != Double.doubleToLongBits(ly)
                    || Double.doubleToLongBits(headingRad) != Double.doubleToLongBits(lh);
            long now = dueAt(changed);
            if (now < 0) return;
            lx = xMeters;
            ly = yMeters;
            lh = headingRad;
            log.ring.putPose(id, xMeters, yMeters, headingRad, now);
        }

        /** Same, from inches (FTC and Pedro units); stored in meters. */
        public void setInches(double xInches, double yInches, double headingRad) {
            set(xInches * METERS_PER_INCH, yInches * METERS_PER_INCH, headingRad);
        }

        public double x() { return x; }
        public double y() { return y; }
        public double heading() { return heading; }

        /** Show x and y (and heading) with this many digits after the point; see {@link Number#decimals(int)}. */
        public Pose decimals(int n) {
            setDecimals(n);
            return this;
        }

        @Override public boolean hasValue() { return !Double.isNaN(x); }
        @Override public String latestText() { return Double.isNaN(x) ? "" : x + "," + y + "," + heading; }
    }

    /**
     * Several WPILib {@code Pose2d} structs, a {@code struct:Pose2d[]} (x and y in meters, heading in radians,
     * counter-clockwise). {@code set} copies the arrays when their contents changed, so callers may reuse them.
     */
    public static final class Poses extends Channel {
        /** One value: x, y, heading for each pose. Never changed once made; {@code text} is made when needed. */
        private static final class Snapshot {
            final double[] v;
            volatile String text;

            Snapshot(double[] v) {
                this.v = v;
            }
        }

        private volatile Snapshot latest;

        Poses(MatchLog log, String name, Policy policy) {
            super(log, name, POSES_TYPE, "m", policy);
        }

        /** The first {@code count} poses of the three arrays (meters, radians). Null arrays count as empty. */
        public void set(double[] xMeters, double[] yMeters, double[] headingRad, int count) {
            set(xMeters, yMeters, headingRad, count, 1.0);
        }

        /** Same, from inches (FTC and Pedro units); stored in meters. */
        public void setInches(double[] xInches, double[] yInches, double[] headingRad, int count) {
            set(xInches, yInches, headingRad, count, METERS_PER_INCH);
        }

        private void set(double[] x, double[] y, double[] h, int count, double scale) {
            int n = Math.max(0, count);
            n = Math.min(n, x == null ? 0 : x.length);
            n = Math.min(n, y == null ? 0 : y.length);
            n = Math.min(n, h == null ? 0 : h.length);
            Snapshot was = latest;
            boolean changed = was == null || was.v.length != 3 * n;
            for (int i = 0; !changed && i < n; i++) {
                changed = Double.doubleToLongBits(x[i] * scale) != Double.doubleToLongBits(was.v[3 * i])
                        || Double.doubleToLongBits(y[i] * scale) != Double.doubleToLongBits(was.v[3 * i + 1])
                        || Double.doubleToLongBits(h[i]) != Double.doubleToLongBits(was.v[3 * i + 2]);
            }
            Snapshot now = was;
            if (changed) {
                double[] v = new double[3 * n];
                for (int i = 0; i < n; i++) {
                    v[3 * i] = x[i] * scale;
                    v[3 * i + 1] = y[i] * scale;
                    v[3 * i + 2] = h[i];
                }
                now = new Snapshot(v);
                latest = now;
            }
            long at = dueAt(changed);
            if (at < 0) return;
            log.ring.putDoubles(id, now.v, now.v.length, at);
        }

        /** How many poses the latest value has (0 before the first set). */
        public int count() {
            Snapshot s = latest;
            return s == null ? 0 : s.v.length / 3;
        }

        /**
         * Copies the latest value into {@code into} (x, y, heading for each pose, as many whole poses as fit) and
         * returns how many poses it has; -1 before the first set. One consistent value even while the robot sets it.
         */
        public int copyLatest(double[] into) {
            Snapshot s = latest;
            if (s == null) return -1;
            int n = Math.min(s.v.length, into == null ? 0 : into.length / 3 * 3);
            if (n > 0) System.arraycopy(s.v, 0, into, 0, n);
            return s.v.length / 3;
        }

        /** Show each pose's numbers with this many digits after the point; see {@link Number#decimals(int)}. */
        public Poses decimals(int n) {
            setDecimals(n);
            return this;
        }

        @Override public boolean hasValue() { return latest != null; }

        /** {@code x;y;heading} for each pose, separated by {@code |} ("" for none). */
        @Override public String latestText() {
            Snapshot s = latest;
            if (s == null) return "";
            String t = s.text;
            if (t == null) {
                StringBuilder b = new StringBuilder(s.v.length * 8);
                for (int i = 0; i < s.v.length; i += 3) {
                    if (i > 0) b.append('|');
                    b.append(s.v[i]).append(';').append(s.v[i + 1]).append(';').append(s.v[i + 2]);
                }
                t = b.toString();
                s.text = t;
            }
            return t;
        }
    }

    /** A number the live dashboard can change; see {@link MatchLog#tunable}. {@link Command} is the other kind. */
    public static class Tunable extends Channel {
        public enum Result { OK, READONLY, OUT_OF_RANGE }

        /** {@link #kind()} of an ordinary tunable and of a {@link Command}. */
        public static final String NUMBER = "number", COMMAND = "command";

        final double min, max;
        private final DoubleSupplier getter;
        final DoubleConsumer setter;
        double initial = Double.NaN;
        private long lastBits;

        Tunable(MatchLog log, String name, String unit, Policy policy, double min, double max, DoubleSupplier getter,
                DoubleConsumer setter) {
            super(log, name, WpiLogWriter.DOUBLE, unit, policy);
            this.min = min;
            this.max = max;
            this.getter = getter;
            this.setter = setter;
        }

        public double min() { return min; }
        public double max() { return max; }
        public double get() { return getter.getAsDouble(); }
        /** The value when it was declared (NaN for a {@link Command}: it has none until the first {@code SET}). */
        public double initial() { return initial; }
        /** {@link #NUMBER} or {@link #COMMAND}. */
        public String kind() { return NUMBER; }

        /** Show this many digits after the point; see {@link Number#decimals(int)}. */
        public Tunable decimals(int n) {
            setDecimals(n);
            return this;
        }

        /** Changes the value if tuning is allowed and it is within limits; logs it and a Tune event. */
        public Result apply(double v) {
            Result r = check(v);
            if (r != Result.OK) return r;
            double was = get();
            setter.accept(v);
            record(v);
            log.event("Tune", name + " = " + format(v) + " (was " + format(was) + ")");
            return Result.OK;
        }

        final Result check(double v) {
            if (!log.tuningAllowed || log.closed) return Result.READONLY;
            if (Double.isNaN(v) || v < min || v > max) return Result.OUT_OF_RANGE;
            return Result.OK;
        }

        /** Logs the current value if the code changed it itself (optional; call it every loop if it might). */
        public void sync() {
            record(get());
        }

        synchronized void record(double v) {
            long bits = Double.doubleToLongBits(v);
            boolean first = !written;
            long now = dueAt(bits != lastBits);
            if (now < 0) return;
            lastBits = bits;
            log.ring.putDouble(id, v, now);
            Listener l = log.listener;
            if (l != null && !first) {
                try {
                    l.onTune(log, this, v);
                } catch (Throwable ignored) {
                    // a listener never breaks logging
                }
            }
        }

        @Override public boolean hasValue() { return true; }
        @Override public String latestText() { return String.valueOf(get()); }
    }

    /**
     * A tunable for values sent again and again (heartbeats, jog commands); see {@link MatchLog#command}. Its
     * {@code SET}s are not logged one by one: "started" and "stopped" events, and the value at most once a second.
     */
    public static final class Command extends Tunable {
        /** No {@code SET} for this long: the command has stopped. */
        public static final long QUIET_NS = 1_000_000_000L;

        private volatile double latest = Double.NaN;
        private volatile boolean hasValue;
        private boolean active, unwritten;                    // under this
        private long lastSetNs;                               // under this

        Command(MatchLog log, String name, String unit, double min, double max, DoubleConsumer setter) {
            super(log, name, unit, Policy.maxHz(1), min, max, null, setter);
        }

        @Override public String kind() { return COMMAND; }

        @Override public Command decimals(int n) {
            setDecimals(n);
            return this;
        }

        /** The last value applied (NaN before the first). */
        @Override public double get() { return latest; }

        /** Whether a {@code SET} came in the last second. */
        public synchronized boolean active() { return active; }

        /** Runs the setter; the first after a quiet second logs "started". Not logged as a Tune, not pushed. */
        @Override public Result apply(double v) {
            Result r = check(v);
            if (r != Result.OK) return r;
            setter.accept(v);
            synchronized (this) {                            // events in here keep started/stopped in order
                latest = v;
                hasValue = true;
                lastSetNs = System.nanoTime();
                if (!active) {
                    active = true;
                    log.event("Command " + name, "started");
                }
                long at = dueAt(true);                        // at most once a second (Policy.maxHz(1))
                unwritten = at < 0;
                if (at >= 0) log.ring.putDouble(id, v, at);
            }
            return Result.OK;
        }

        /** Nothing to do: a command's value comes only from {@code SET}. */
        @Override public void sync() {}

        /** Ends it if no {@code SET} came for {@link #QUIET_NS} before {@code nowNanos}. */
        void stopIfQuiet(long nowNanos) {
            stop(nowNanos, true);
        }

        /** Ends it now if active (at close). */
        void stopNow() {
            stop(0, false);
        }

        /** The last value (if the rate limit held it back), then "stopped". */
        private synchronized void stop(long nowNanos, boolean onlyIfQuiet) {
            if (!active || (onlyIfQuiet && nowNanos - lastSetNs < QUIET_NS)) return;
            active = false;
            if (unwritten && !log.closed) log.ring.putDouble(id, latest, System.nanoTime());
            unwritten = false;
            log.event("Command " + name, "stopped");
        }

        @Override public boolean hasValue() { return hasValue; }
        @Override public String latestText() { return hasValue ? String.valueOf(latest) : ""; }
    }
}
