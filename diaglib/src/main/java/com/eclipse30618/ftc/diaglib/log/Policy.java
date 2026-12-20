package com.eclipse30618.ftc.diaglib.log;

/** When a channel's {@code set()} writes to the log. The latest value is always kept for the live server. */
public final class Policy {
    /** Every call writes (the default for numbers and poses). */
    public static final Policy EVERY_LOOP = new Policy("every loop", 0, false);
    /** Only a different value writes (the default for flags, integers and text). The first call always writes. */
    public static final Policy ON_CHANGE = new Policy("on change", 0, true);

    final String label;
    final long minIntervalNs;
    final boolean onChange;

    private Policy(String label, long minIntervalNs, boolean onChange) {
        this.label = label;
        this.minIntervalNs = minIntervalNs;
        this.onChange = onChange;
    }

    /** At most {@code hz} writes a second; keep calling {@code set()} every loop and the latest gets written. */
    public static Policy maxHz(double hz) {
        if (!(hz > 0)) throw new IllegalArgumentException("hz must be > 0: " + hz);
        return new Policy("max " + trim(hz) + " Hz", Math.round(1e9 / hz), false);
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    @Override public String toString() {
        return label;
    }
}
