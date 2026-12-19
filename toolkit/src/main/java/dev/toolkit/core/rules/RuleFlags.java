package dev.toolkit.core.rules;

/**
 * Runtime flags read by hot paths (chunk compilation, camera setup) and by the
 * client rule behaviours.
 *
 * <p>Mixins cannot be un-applied, so every mixin is applied once and gated by one
 * of these flags at runtime. Turning a rule off clears the flag; it never
 * re-transforms a class. The fields are volatile because the chunk compiler runs
 * on worker threads.
 */
public final class RuleFlags {

    private static volatile boolean freecam;
    private static volatile boolean xray;

    private RuleFlags() {}

    public static boolean freecam() {
        return freecam;
    }

    public static boolean xray() {
        return xray;
    }

    public static void set(String flag, boolean value) {
        if (RuleCatalog.FLAG_FREECAM.equals(flag)) {
            freecam = value;
        } else if (RuleCatalog.FLAG_XRAY.equals(flag)) {
            xray = value;
        }
    }

    public static boolean get(String flag) {
        return switch (flag) {
            case RuleCatalog.FLAG_FREECAM -> freecam;
            case RuleCatalog.FLAG_XRAY -> xray;
            default -> false;
        };
    }

    /** Test/reload helper: drops every flag without touching the engine's toggles. */
    public static void clearAll() {
        freecam = false;
        xray = false;
    }
}
