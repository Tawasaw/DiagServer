package com.eclipse30618.ftc.diaglib.log;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a run was: alliance, build and anything else a team wants on every log (git commit, robot, driver).
 * Goes into the file header as JSON and into {@code /Metadata/<key>} entries; {@link MatchLog} adds the
 * OpMode, start time and diaglib version.
 */
public final class RunInfo {
    private final Map<String, String> values = new LinkedHashMap<>();

    private RunInfo() {}

    public static RunInfo of(String alliance, String build) {
        return new RunInfo().with("alliance", alliance).with("build", build);
    }

    public static RunInfo empty() {
        return new RunInfo();
    }

    /** Adds or replaces one value; null becomes "". */
    public RunInfo with(String key, Object value) {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("empty key");
        values.put(key, value == null ? "" : String.valueOf(value));
        return this;
    }

    public String get(String key) {
        return values.get(key);
    }

    public Map<String, String> values() {
        return Collections.unmodifiableMap(values);
    }

    /** {"key":"value",...}, in the order added. */
    public String toJson() {
        StringBuilder b = new StringBuilder("{");
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (b.length() > 1) b.append(',');
            quote(b, e.getKey()).append(':');
            quote(b, e.getValue());
        }
        return b.append('}').toString();
    }

    static StringBuilder quote(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"');
    }
}
