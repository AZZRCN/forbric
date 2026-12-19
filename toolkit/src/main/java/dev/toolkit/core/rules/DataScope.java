package dev.toolkit.core.rules;

/**
 * Where the DATA a {@link Capability#PREDICT} capability needs actually lives,
 * from this client's point of view. This is the axis a prediction's badge is
 * derived from: every present scope yields {@link Badge#OK} (the replay is
 * exact by construction), every absent scope yields
 * {@link Badge#UNAVAILABLE} (the UI names what is missing and shows no value).
 *
 * <p>The distinction that matters is <b>not</b> "singleplayer vs multiplayer".
 * A remote server usually never syncs the seed needed to replay its loot
 * generation, but the enchanting menu's seed is a vanilla protocol data slot
 * and is present on a remote client too. Only a per-input scope can say that
 * honestly, and the UI prints it.
 */
public enum DataScope {

    /** The value is already on a client object (held item, open menu field). */
    CLIENT(true, "client memory", "the value is on a client object the UI already reads"),

    /** The value is in the integrated server of this same process (singleplayer). */
    INTEGRATED_SERVER(true, "integrated server (singleplayer)",
            "the client process owns the integrated server, so the server-side object is local"),

    /** The value is sent to the client by the vanilla protocol. */
    SYNCED_TO_CLIENT(true, "synced to the client by the protocol",
            "the vanilla protocol carries this value to the client, so a remote server works too"),

    /** The value exists only on a remote server; the client never receives it. */
    REMOTE_ONLY(false, "remote server only",
            "the remote server holds it and does not send it to the client"),

    /** The input is simply not available yet (no menu open, no container, seed 0). */
    ABSENT(false, "not present on this client",
            "the input the replay needs is not available right now");

    private final boolean present;
    private final String label;
    private final String why;

    DataScope(boolean present, String label, String why) {
        this.present = present;
        this.label = label;
        this.why = why;
    }

    /** True when the data is on this client (memory, integrated server, or synced). */
    public boolean present() {
        return this.present;
    }

    public String label() {
        return this.label;
    }

    /** One line: why this scope does or does not allow a prediction. */
    public String why() {
        return this.why;
    }

    /** Translation key of the scope label, used by the GUI. */
    public String key() {
        return "toolkit.scope." + name().toLowerCase(java.util.Locale.ROOT);
    }

    /** Translation key of the one-line explanation, used by the GUI. */
    public String whyKey() {
        return key() + ".why";
    }
}
