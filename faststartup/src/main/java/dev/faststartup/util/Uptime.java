package dev.faststartup.util;

import java.lang.management.ManagementFactory;

/**
 * JVM uptime in milliseconds, the same clock {@code -Xlog:class+load} prints,
 * so the benchmark can line up the mod's warm end with the JVM's own class-load
 * log. Cached after the first read; reading the MX bean is not free.
 */
public final class Uptime {

    private static volatile long offsetNanos = Long.MIN_VALUE;

    private Uptime() {}

    public static long nowMs() {
        try {
            long offset = offsetNanos;
            if (offset == Long.MIN_VALUE) {
                long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
                offset = System.nanoTime() - uptimeMs * 1_000_000L;
                offsetNanos = offset;
            }
            return Math.max(0L, (System.nanoTime() - offset) / 1_000_000L);
        } catch (Throwable ignored) {
            return System.nanoTime() / 1_000_000L;
        }
    }
}
