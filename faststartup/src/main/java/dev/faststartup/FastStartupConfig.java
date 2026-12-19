package dev.faststartup;

/**
 * Configuration and thread-sizing rules.
 *
 * <p>Everything is a system property so a player can change it in the launcher
 * without editing a file the mod owns, and so the benchmark can pin it. A
 * malformed value is ignored and the safe default is used; parsing never throws.
 *
 * <pre>
 *   -Dfaststartup.enabled=false        off switch: the mod does nothing at all
 *   -Dfaststartup.warm.enabled         class pre-warming (default true)
 *   -Dfaststartup.warm.budget.ms       wall-clock budget for warming (default 3000)
 *   -Dfaststartup.warm.max.classes     hard class cap (default 6000)
 *   -Dfaststartup.warm.threads         override the 2..4 bounded pool (0 = auto)
 *   -Dfaststartup.mods.enabled         include classes from other mods' jars (default true)
 *   -Dfaststartup.prefetch.enabled     raw-file page-cache prefetch (default true)
 *   -Dfaststartup.prefetch.budget.bytes byte budget (default 96 MiB)
 *   -Dfaststartup.prefetch.threads     override the bounded pool (0 = auto)
 *   -Dfaststartup.pools.enabled        set max.bg.threads when nothing else did (default true)
 *   -Dfaststartup.canary.enabled       warm the non-initialising canary (default true)
 * </pre>
 */
public final class FastStartupConfig {

    private FastStartupConfig() {}

    public static boolean enabled() {
        return bool("faststartup.enabled", true);
    }

    public static boolean warmEnabled() {
        return bool("faststartup.warm.enabled", true);
    }

    public static boolean prefetchEnabled() {
        return bool("faststartup.prefetch.enabled", true);
    }

    public static boolean includeModClasses() {
        return bool("faststartup.mods.enabled", true);
    }

    public static boolean poolsEnabled() {
        return bool("faststartup.pools.enabled", true);
    }

    public static boolean canaryEnabled() {
        return bool("faststartup.canary.enabled", true);
    }

    public static long warmBudgetMs() {
        return longValue("faststartup.warm.budget.ms", 3000L, 0L, 120_000L);
    }

    public static int warmMaxClasses() {
        return (int) longValue("faststartup.warm.max.classes", 6000L, 0L, 500_000L);
    }

    public static int warmThreads() {
        return threads("faststartup.warm.threads");
    }

    public static long prefetchBudgetBytes() {
        return longValue("faststartup.prefetch.budget.bytes", 96L * 1024L * 1024L, 0L, 8L * 1024L * 1024L * 1024L);
    }

    public static int prefetchThreads() {
        return threads("faststartup.prefetch.threads");
    }

    /**
     * The bounded pool size the brief asks for: {@code cores - 1}, capped at 4,
     * floored at 2. On a 1-core machine the floor of 2 still leaves the main
     * thread runnable; on a 16-core box it does not spawn 15 warmers.
     */
    public static int boundedThreadsFor(int cores) {
        return Math.max(2, Math.min(4, cores - 1));
    }

    public static int cores() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    private static int threads(String key) {
        int override = (int) longValue(key, 0L, 0L, 64L);
        if (override > 0) {
            return Math.max(1, override);
        }
        return boundedThreadsFor(cores());
    }

    private static boolean bool(String key, boolean def) {
        try {
            String raw = System.getProperty(key);
            if (raw == null) {
                return def;
            }
            return !"false".equalsIgnoreCase(raw.trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long longValue(String key, long def, long min, long max) {
        try {
            String raw = System.getProperty(key);
            if (raw == null) {
                return def;
            }
            long value = Long.parseLong(raw.trim());
            if (value < min || value > max) {
                return def;
            }
            return value;
        } catch (Throwable ignored) {
            return def;
        }
    }

    /** A compact description used in the BEGIN record. */
    public static String describe() {
        return "version=" + version()
                + " cores=" + cores()
                + " warm=" + warmEnabled()
                + " warmThreads=" + warmThreads()
                + " warmBudgetMs=" + warmBudgetMs()
                + " warmMaxClasses=" + warmMaxClasses()
                + " modClasses=" + includeModClasses()
                + " prefetch=" + prefetchEnabled()
                + " prefetchThreads=" + prefetchThreads()
                + " prefetchBudgetBytes=" + prefetchBudgetBytes()
                + " pools=" + poolsEnabled()
                + " canary=" + canaryEnabled();
    }

    public static String version() {
        try {
            String v = FastStartupConfig.class.getPackage().getImplementationVersion();
            return v == null ? "dev" : v;
        } catch (Throwable ignored) {
            return "dev";
        }
    }
}
