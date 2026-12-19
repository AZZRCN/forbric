package dev.faststartup;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared, lock-free counters for the four phases. The {@code /faststartup
 * status} client command and the end-of-startup record read the same values, so
 * a player and the benchmark see one set of numbers.
 */
public final class StartupMetrics {

    public static final AtomicLong warmDiscoveryMs = new AtomicLong(-1);
    public static final AtomicLong warmPhaseMs = new AtomicLong(-1);
    public static final AtomicInteger warmWarmed = new AtomicInteger(-1);
    public static final AtomicInteger warmFailed = new AtomicInteger(-1);
    public static final AtomicInteger warmConsidered = new AtomicInteger(-1);
    public static final AtomicInteger warmThreads = new AtomicInteger(-1);
    public static volatile String warmStoppedBecause = "not-started";
    public static volatile boolean warmCanaryInitialised = true;
    public static volatile boolean warmCanaryWarmed = false;

    public static final AtomicLong prefetchBytes = new AtomicLong(-1);
    public static final AtomicInteger prefetchFiles = new AtomicInteger(-1);
    public static final AtomicLong prefetchMs = new AtomicLong(-1);
    public static volatile String prefetchStoppedBecause = "not-started";

    public static volatile long startUptimeMs = -1;
    public static volatile long milestoneUptimeMs = -1;
    public static volatile String milestoneReason = "none";

    private StartupMetrics() {}

    public static String warmSummary() {
        return "discoveryMs=" + warmDiscoveryMs.get()
                + " warmMs=" + warmPhaseMs.get()
                + " warmed=" + warmWarmed.get()
                + " failed=" + warmFailed.get()
                + " considered=" + warmConsidered.get()
                + " threads=" + warmThreads.get()
                + " stopped=" + warmStoppedBecause
                + " canaryInitialised=" + warmCanaryInitialised;
    }

    public static String prefetchSummary() {
        return "bytes=" + prefetchBytes.get()
                + " files=" + prefetchFiles.get()
                + " ms=" + prefetchMs.get()
                + " stopped=" + prefetchStoppedBecause;
    }
}
