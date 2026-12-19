package dev.toolkit.core.automation;

/**
 * Why a path search or a walk ended. A failure is always one of these named
 * reasons, never a generic timeout or a silent hang. The first six are search
 * results; the last three are execution (walk) stop reasons.
 */
public enum PathStatus {
    /** A path to the target was found. */
    FOUND("path found"),
    /** The search exhausted every reachable position inside its envelope. */
    TARGET_UNREACHABLE("target unreachable"),
    /** The node or time budget ran out before the target was reached. */
    NO_PATH_WITHIN_BUDGET("no path within budget"),
    /** The only way toward the target is through lava/fire/cactus. */
    BLOCKED_BY_DAMAGING("blocked by a damaging block"),
    /** The player starts inside a damaging block. */
    START_BLOCKED("start position is damaging"),
    /** The target (or the start) is in an unloaded chunk. */
    TARGET_NOT_LOADED("target is not loaded"),
    /** The player drifted off the path for longer than the replan tolerance. */
    DEVIATION_TOO_LARGE("deviation too large"),
    /** The walk stopped making progress along its own path. */
    WALK_STALLED("walk stalled"),
    /** The next step would be a fall deeper than the configured limit. */
    FALL_TOO_DEEP("fall deeper than the configured limit");

    private final String label;

    PathStatus(String label) {
        this.label = label;
    }

    /** Short, stable, human-readable reason used in task messages and evidence. */
    public String label() {
        return this.label;
    }

    public boolean found() {
        return this == FOUND;
    }

    /** Translation key of the named reason, used by the GUI. */
    public String key() {
        return "toolkit.path." + name().toLowerCase(java.util.Locale.ROOT);
    }
}
