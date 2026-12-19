package dev.forbric.platform.neoforge.fabric.transform;

/**
 * Raised when an access widener cannot be translated <b>faithfully</b>.
 *
 * <p>This type exists because a silently dropped access widener entry is the
 * worst possible outcome: the mod loads, and then dies much later with an
 * {@code IllegalAccessError} whose message names a Minecraft class and gives no
 * hint that the cause was an unapplied widener. Every untranslatable construct
 * therefore throws here instead of being skipped.
 */
public class AwTranslationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AwTranslationException(String message) {
        super(message);
    }

    public AwTranslationException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Builds the standard "untranslatable construct" failure. */
    public static AwTranslationException untranslatable(String origin, int line, String entry, String reason) {
        return new AwTranslationException(
                "Cannot translate access widener entry at " + origin + ":" + line + ": " + entry
                        + System.lineSeparator() + "  reason: " + reason);
    }
}
