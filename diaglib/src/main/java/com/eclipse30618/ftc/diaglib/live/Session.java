package com.eclipse30618.ftc.diaglib.live;

import com.eclipse30618.ftc.diaglib.log.MatchLog;
import com.eclipse30618.ftc.diaglib.log.RunInfo;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * One protocol-3 client: takes its command lines in ({@link #receive}) and produces lines (and file bytes)
 * through an {@link Output}. No sockets here, so every message can be tested directly; see
 * {@code docs/protocol.md} for the protocol itself.
 */
final class Session implements LiveHub.Client {
    static final int PROTOCOL_VERSION = 3;
    static final int DEFAULT_RATE_HZ = 20;

    /** Where a session's lines go (an {@link OutQueue} in the server). None of these may block. */
    interface Output {
        /** A line that may be dropped if the client is behind (DATA, EVENT). */
        void push(String line);

        /** A line that must arrive (replies, DESCRIBE, TUNE, RUN). */
        void send(String line);

        /** {@code line} (LOGDATA) and then exactly {@code size} bytes of {@code file}. */
        void sendFile(String line, File file, long size);
    }

    private static final Pattern NUMBER = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?");
    private static final Pattern WHOLE = Pattern.compile("\\d{1,9}");

    private final LiveHub hub;
    private final LogFiles logs;
    private final Output out;

    // Under hub.lock:
    private boolean greeted;               // sent HOWDY: gets the pushes
    private boolean all;                   // SUB ALL
    private String[] names;                // SUB a,b; null = no subscription (unless all)
    private long intervalNs;
    private long nextDue;
    private LiveHub.Description resolvedFor;
    private MatchLog.Channel[] resolved;

    Session(LiveHub hub, LogFiles logs, Output out) {
        this.hub = hub;
        this.logs = logs;
        this.out = out;
    }

    // ---- From the client -------------------------------------------------------------------------------

    /** Handles one line from the client (without its LF; a trailing CR is ignored). */
    void receive(String line) {
        if (line == null) return;
        String s = trim(line);
        if (s.isEmpty()) return;
        int sp = firstSpace(s);
        String command = (sp < 0 ? s : s.substring(0, sp)).toUpperCase(Locale.ROOT);
        String args = sp < 0 ? "" : trim(s.substring(sp + 1));
        switch (command) {
            case "HOWDY": howdy(); break;
            case "SUB": sub(args); break;
            case "SET": set(args); break;
            case "LOGS": out.send("LOGLIST " + logs.listJson()); break;
            case "GETLOG": getLog(args); break;
            case "DELLOG": delLog(args); break;
            case "PING": out.send(args.isEmpty() ? "PONG" : "PONG " + args); break;
            default: error("unknown", oneLine(sp < 0 ? s : s.substring(0, sp)));
        }
    }

    /** The client sent a line longer than the limit (it was discarded). */
    void tooLong() {
        error("invalid", "line too long");
    }

    /** DESCRIBE, then the run's latest events (for a client connecting mid-run), then the pushes start. */
    private void howdy() {
        synchronized (hub.lock) {
            greeted = true;
            out.send(describe(hub.description(), hub.maxRateHz()));
            for (LiveHub.Push p : hub.recentEvents()) out.push(event(p));
        }
    }

    private void sub(String args) {
        if (args.isEmpty()) {
            error("invalid", "SUB needs ALL, NONE or a list of channel names");
            return;
        }
        String[] words = args.split("[ \\t]+");
        int rate = DEFAULT_RATE_HZ;
        String list = args;
        String last = words[words.length - 1];
        if (last.regionMatches(true, 0, "rate=", 0, 5)) {
            String n = last.substring(5);
            if (!WHOLE.matcher(n).matches() || Integer.parseInt(n) < 1) {
                error("invalid", "rate must be a whole number of lines per second, at least 1: " + oneLine(n));
                return;
            }
            rate = Integer.parseInt(n);
            list = trim(args.substring(0, args.length() - last.length()));
            if (list.isEmpty()) {
                error("invalid", "SUB needs ALL, NONE or a list of channel names");
                return;
            }
        }
        for (int i = 0; i < words.length - 1; i++) {
            if (words[i].regionMatches(true, 0, "rate=", 0, 5)) {
                error("invalid", "rate= must be the last word");
                return;
            }
        }
        String[] wanted = null;
        boolean wantAll = false;
        if (list.equalsIgnoreCase("ALL") || list.equals("*")) {
            wantAll = true;
        } else if (!list.equalsIgnoreCase("NONE")) {
            wanted = list.split(",", -1);
            for (int i = 0; i < wanted.length; i++) {
                wanted[i] = trim(wanted[i]);
                if (wanted[i].isEmpty()) {
                    error("invalid", "empty channel name");
                    return;
                }
            }
        }
        rate = Math.min(rate, hub.maxRateHz());
        synchronized (hub.lock) {
            all = wantAll;
            names = wanted;
            intervalNs = 1_000_000_000L / rate;
            nextDue = 0;
            resolvedFor = null;
            out.send("OK");
        }
    }

    private void set(String args) {
        int eq = args.indexOf('=');
        if (eq < 0) {
            error("invalid", "SET needs name=value");
            return;
        }
        String name = trim(args.substring(0, eq)), text = trim(args.substring(eq + 1));
        if (name.isEmpty()) {
            error("invalid", "SET needs name=value");
            return;
        }
        if (!NUMBER.matcher(text).matches()) {
            error("invalid", "not a number: " + oneLine(text));
            return;
        }
        double v = Double.parseDouble(text);
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            error("invalid", "not a number: " + oneLine(text));
            return;
        }
        synchronized (hub.lock) {          // the OK goes out before the TUNE it causes
            MatchLog.Tunable t = hub.description().tunable(name);
            if (t == null) {
                error("unknown", oneLine(name));
                return;
            }
            MatchLog.Tunable.Result r = t.apply(v);
            if (r == MatchLog.Tunable.Result.OK) {
                out.send("OK");
            } else if (r == MatchLog.Tunable.Result.READONLY) {
                error("readonly", "tuning is off");
            } else {
                error("range", oneLine(name) + " must be within [" + t.min() + ", " + t.max() + "]");
            }
        }
    }

    private void getLog(String name) {
        if (!LogFiles.validName(name)) {
            error("invalid", "not a log file name: " + oneLine(name));
            return;
        }
        File f = logs.find(name);
        if (f == null) {
            error("unknown", "no such log: " + name);
            return;
        }
        long size = f.length();
        try {
            new FileInputStream(f).close();
        } catch (IOException e) {
            error("io", oneLine(e.toString()));
            return;
        }
        out.sendFile("LOGDATA " + name + " " + size, f, size);
    }

    private void delLog(String name) {
        if (!LogFiles.validName(name)) {
            error("invalid", "not a log file name: " + oneLine(name));
            return;
        }
        File f = logs.find(name);
        if (f == null) {
            error("unknown", "no such log: " + name);
            return;
        }
        if (MatchLog.isRecording(f)) {
            error("busy", "still recording: " + name);
            return;
        }
        if (f.delete()) {
            out.send("OK");
        } else {
            error("io", "could not delete " + name);
        }
    }

    private void error(String code, String text) {
        out.send(text == null || text.isEmpty() ? "ERR " + code : "ERR " + code + " " + text);
    }

    // ---- From the hub ----------------------------------------------------------------------------------

    @Override public void described(LiveHub.Description d) {
        if (greeted) out.send(describe(d, hub.maxRateHz()));
    }

    @Override public void pushed(LiveHub.Description d, LiveHub.Push p) {
        if (!greeted) return;
        switch (p.kind) {
            case EVENT:
                out.push(event(p));
                break;
            case TUNE:
                out.send("TUNE " + p.tunable.name() + "=" + p.value);
                break;
            case PHASE:
                out.send("RUN " + run(p.log, p.text));
                break;
            default:
                break;
        }
    }

    @Override public void tick(LiveHub.Description d, long now) {
        if (d.log == null || (!all && names == null)) return;
        if (nextDue != 0 && now < nextDue) return;
        nextDue = nextDue == 0 || now - nextDue >= intervalNs ? now + intervalNs : nextDue + intervalNs;
        out.push(data(d, now));
    }

    private String data(LiveHub.Description d, long now) {
        StringBuilder b = new StringBuilder(16 + 12 * d.channels.size());
        b.append("DATA ").append(d.log.micros(now));
        if (all) {
            for (MatchLog.Channel c : d.channels) value(b.append(','), c);
        } else {
            if (resolvedFor != d) {
                resolved = new MatchLog.Channel[names.length];
                for (int i = 0; i < names.length; i++) {
                    for (MatchLog.Channel c : d.channels) {
                        if (c.name().equals(names[i])) {
                            resolved[i] = c;
                            break;
                        }
                    }
                }
                resolvedFor = d;
            }
            for (MatchLog.Channel c : resolved) value(b.append(','), c);
        }
        return b.toString();
    }

    /**
     * A DATA value: the latest value as text, with ',' as ';' and CR/LF as spaces (a pose is x;y;heading, a pose
     * array x;y;heading|x;y;heading|...).
     */
    private static void value(StringBuilder b, MatchLog.Channel c) {
        if (c == null) return;
        String s;
        try {
            s = c.latestText();
        } catch (RuntimeException e) {
            return;                                          // a tunable getter that failed: no value
        }
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            b.append(ch == ',' ? ';' : ch == '\n' || ch == '\r' ? ' ' : ch);
        }
    }

    // ---- Formats ---------------------------------------------------------------------------------------

    static String describe(LiveHub.Description d, int maxRateHz) {
        StringBuilder b = new StringBuilder(256 + 96 * d.channels.size());
        b.append("DESCRIBE {");
        Json.key(b, "protocol_version").append(PROTOCOL_VERSION);
        Json.str(Json.key(b, "diaglib"), MatchLog.VERSION);
        Json.key(b, "revision").append(d.revision);
        Json.key(b, "max_rate_hz").append(maxRateHz);
        Json.key(b, "run");
        if (d.log == null) {
            b.append("null");
        } else {
            RunInfo info = d.log.info();
            b.append('{');
            Json.str(Json.key(b, "opMode"), d.log.opModeName());
            Json.str(Json.key(b, "alliance"), orEmpty(info.get("alliance")));
            Json.str(Json.key(b, "build"), orEmpty(info.get("build")));
            Json.str(Json.key(b, "phase"), d.log.phaseName());
            Json.str(Json.key(b, "started"), orEmpty(info.get("started")));
            Json.str(Json.key(b, "file"), d.log.file().getName());
            Boolean auto = d.log.autonomous();
            if (auto != null) Json.str(Json.key(b, "mode"), auto ? "AUTONOMOUS" : "TELEOP");
            // The rest of the run information (git, tree, program, robot.* outline, ...) as in the log header.
            for (java.util.Map.Entry<String, String> e : info.values().entrySet()) {
                String k = e.getKey();
                if (k.equals("alliance") || k.equals("build") || k.equals("started") || k.equals("opMode")
                        || k.equals("mode")) {
                    continue;
                }
                Json.str(Json.key(b, k), orEmpty(e.getValue()));
            }
            b.append('}');
        }
        Json.key(b, "channels").append('[');
        for (MatchLog.Channel c : d.channels) {
            if (b.charAt(b.length() - 1) != '[') b.append(',');
            b.append('{');
            Json.str(Json.key(b, "name"), c.name());
            Json.str(Json.key(b, "type"), c.type());
            Json.str(Json.key(b, "unit"), c.unit());
            Json.str(Json.key(b, "group"), c.group());
            Json.str(Json.key(b, "policy"), c.policy().toString());
            int decimals = c.decimals();
            if (decimals >= 0) Json.key(b, "decimals").append(decimals);
            b.append('}');
        }
        b.append(']');
        Json.key(b, "tunables").append('[');
        for (MatchLog.Tunable t : d.tunables) {
            if (b.charAt(b.length() - 1) != '[') b.append(',');
            b.append('{');
            Json.str(Json.key(b, "name"), t.name());
            Json.str(Json.key(b, "kind"), t.kind());
            Json.str(Json.key(b, "type"), t.type());
            Json.str(Json.key(b, "unit"), t.unit());
            Json.num(Json.key(b, "min"), t.min());
            Json.num(Json.key(b, "max"), t.max());
            Json.num(Json.key(b, "initial"), t.initial());
            double v;
            try {
                v = t.get();
            } catch (RuntimeException e) {
                v = Double.NaN;
            }
            Json.num(Json.key(b, "value"), v);
            Json.key(b, "readonly").append(d.readonly);
            b.append('}');
        }
        b.append(']');
        Json.key(b, "cameras").append('[');
        List<String> cams = new ArrayList<>(d.cameras);
        for (int i = 0; i < cams.size(); i++) {
            if (i > 0) b.append(',');
            b.append(cams.get(i));
        }
        b.append(']');
        return b.append('}').toString();
    }

    static String event(LiveHub.Push p) {
        return "EVENT " + p.micros + " " + oneLine(p.text);
    }

    static String run(MatchLog log, String phase) {
        StringBuilder b = new StringBuilder("{");
        Json.str(Json.key(b, "opMode"), log.opModeName());
        Json.str(Json.key(b, "phase"), phase);
        return b.append('}').toString();
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    static String oneLine(String s) {
        return s == null ? "" : s.replace('\r', ' ').replace('\n', ' ');
    }

    /** Without the spaces and tabs around it (only those: other characters are part of a name). */
    static String trim(String s) {
        int from = 0, to = s.length();
        while (from < to && (s.charAt(from) == ' ' || s.charAt(from) == '\t')) from++;
        while (to > from && (s.charAt(to - 1) == ' ' || s.charAt(to - 1) == '\t')) to--;
        return s.substring(from, to);
    }

    private static int firstSpace(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ' ' || s.charAt(i) == '\t') return i;
        return -1;
    }
}
