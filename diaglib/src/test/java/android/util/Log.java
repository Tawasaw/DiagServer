package android.util;

/** Host JVM has no Android logcat. FTC RobotLog writes here (MatchLog copies its events to RobotLog). */
public final class Log {
    public static int println(int priority, String tag, String message) { return 0; }
}
