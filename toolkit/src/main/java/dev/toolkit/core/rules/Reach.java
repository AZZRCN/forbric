package dev.toolkit.core.rules;

/**
 * Where a rule's effect actually reaches. This is the authoritative target, and
 * the badge is derived from it by {@link Badge#derive(Reach)}:
 * SERVER_VALIDATED → LOCK, PARTIAL_ON_SERVERS → WARN, and both local reaches →
 * OK. The GUI shows the reach as text next to the badge so the reader can see
 * what the badge was derived from.
 */
public enum Reach {

    /** Effective locally, including the integrated server that owns the world. */
    SINGLEPLAYER("SINGLEPLAYER"),

    /** Client-side rendering only; never touches world data or the server. */
    LOCAL_ONLY_RENDER("LOCAL-ONLY (render)"),

    /** Some of the effect crosses to a remote server, some is corrected. */
    PARTIAL_ON_SERVERS("PARTIAL ON SERVERS"),

    /** The remote server is authoritative and rejects/corrects the effect. */
    SERVER_VALIDATED("SERVER-VALIDATED (will be corrected)");

    private final String label;

    Reach(String label) {
        this.label = label;
    }

    public String label() {
        return this.label;
    }

    /** Translation key of the reach label, used by the GUI. */
    public String key() {
        return "toolkit.reach." + name().toLowerCase(java.util.Locale.ROOT);
    }
}
