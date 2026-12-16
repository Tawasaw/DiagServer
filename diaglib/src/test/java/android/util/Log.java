package android.util;

/** Host JVM has no Android logcat. FTC RobotLog writes here from the CSV worker. */
public final class Log {
    public static int println(int priority, String tag, String message) { return 0; }
}
