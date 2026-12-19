package dev.toolkit.core.automation;

/** The state machine of one task. Only the terminal states end a task. */
public enum TaskStatus {
    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    TIMED_OUT,
    REFUSED;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED
                || this == TIMED_OUT || this == REFUSED;
    }

    public boolean succeeded() {
        return this == SUCCEEDED;
    }

    public String label() {
        return switch (this) {
            case PENDING -> "pending";
            case RUNNING -> "running";
            case SUCCEEDED -> "SUCCEEDED";
            case FAILED -> "FAILED";
            case CANCELLED -> "CANCELLED";
            case TIMED_OUT -> "TIMED OUT";
            case REFUSED -> "REFUSED";
        };
    }

    /** Translation key of the state label, used by the GUI. */
    public String key() {
        return "toolkit.task.status." + name().toLowerCase(java.util.Locale.ROOT);
    }
}
