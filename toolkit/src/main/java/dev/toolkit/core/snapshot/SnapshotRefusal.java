package dev.toolkit.core.snapshot;

/**
 * A named refusal, not a silent clamp. Every rail in the snapshot layer returns
 * or throws one of these, and the code in {@code code()} is what the evidence
 * logs quote.
 */
public final class SnapshotRefusal extends RuntimeException {

    private final String code;

    public SnapshotRefusal(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return this.code;
    }

    /** {@code code: message}, the form used in logs and in the UI status line. */
    public String line() {
        return this.code + ": " + getMessage();
    }
}
