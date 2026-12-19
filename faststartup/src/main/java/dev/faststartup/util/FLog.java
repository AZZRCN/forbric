package dev.faststartup.util;

/**
 * One logging path for both the game log and the launcher stdout log.
 *
 * <p>Lines that begin {@code FASTSTARTUP_} are machine-readable (key=value) and
 * are what the benchmark harness parses. They are prefixed with
 * {@code [FastStartup] } so a human can still find them. Every method is
 * best-effort: a logging failure must never take down a launch.
 */
public final class FLog {

    public static final String PREFIX = "[FastStartup] ";

    private FLog() {}

    public static void info(String message) {
        try {
            System.out.println(PREFIX + message);
            System.out.flush();
        } catch (Throwable ignored) {
            // Logging must never be the thing that breaks a launch.
        }
    }

    public static void warn(String message) {
        try {
            System.out.println(PREFIX + "WARN " + message);
            System.out.flush();
        } catch (Throwable ignored) {
        }
    }

    /** A machine-readable record: {@code [FastStartup] FASTSTARTUP_<key> k=v ...}. */
    public static void marker(String key, String fields) {
        info("FASTSTARTUP_" + key + (fields == null || fields.isEmpty() ? "" : " " + fields));
    }

    public static String kv(String key, Object value) {
        return key + "=" + value;
    }
}
