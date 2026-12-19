package dev.toolkit.core.rules;

/**
 * The tiny interface between the pure rules engine and the live game. The
 * offline self-test implements it with a fake that records modifiers and flags,
 * so apply/clear/idempotency are proven without a game process.
 */
public interface RuleEnvironment {

    /** Add or update the modifier; must be idempotent for the same modifier id. */
    void addModifier(AttributeEffect effect);

    /** Remove the modifier if present; harmless when already removed. */
    void removeModifier(AttributeEffect effect);

    /** Set a runtime flag read by mixins/hot paths. */
    void setFlag(String flag, boolean value);

    /** Read a runtime flag (used by tests and by the UI). */
    boolean flag(String flag);

    void log(String message);
}
