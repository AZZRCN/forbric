package dev.toolkit.core.automation;

/**
 * The hard safety rails. The UI may offer smaller values, but no code path can
 * ask a task for a larger radius, count or duration than these; the constructors
 * clamp before the task ever runs.
 */
public final class AutomationLimits {

    /** Never search further than this from the point the task started. */
    public static final int MAX_RADIUS = 32;
    /** Never target more than this many blocks in one task. */
    public static final int MAX_COUNT = 256;
    /** Five minutes of client ticks: a task that has not finished by then stops. */
    public static final int MAX_DURATION_TICKS = 6000;
    /** At most this many tasks may wait behind the active one. */
    public static final int MAX_PENDING = 8;

    private AutomationLimits() {}

    public static int clampRadius(int radius) {
        return Math.max(1, Math.min(MAX_RADIUS, radius));
    }

    public static int clampCount(int count) {
        return Math.max(1, Math.min(MAX_COUNT, count));
    }

    public static int clampDuration(int ticks) {
        return Math.max(1, Math.min(MAX_DURATION_TICKS, ticks));
    }

    /** Default durations are intentionally short enough to be cancelled by a human. */
    public static int defaultMineDuration(int radius, int count) {
        return clampDuration(Math.max(600, 160 + radius * 40 + count * 80));
    }

    public static int defaultWalkDuration(int blocks) {
        return clampDuration(Math.max(400, 120 + blocks * 30));
    }
}
