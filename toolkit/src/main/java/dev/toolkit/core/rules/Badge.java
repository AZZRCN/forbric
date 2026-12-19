package dev.toolkit.core.rules;

/**
 * The one-at-a-glance severity badge of a rule.
 *
 * <p>These are deliberately unsoftened: {@link #WARN} means the rule works but a
 * remote server may correct, log or punish it, while {@link #SERVER_VALIDATED}
 * means the server is authoritative and the rule is effectively useless there.
 * Those are different promises and the UI explains the difference.
 */
public enum Badge {

    /** Fully effective locally; makes no promise about a remote server. */
    OK("OK", "OK", "Fully effective in singleplayer / the integrated server; no remote promise."),

    /**
     * The effect happens, but a remote server may correct the result, log it, or
     * kick/flag the player. This is the badge for effects that are only partially
     * server-authoritative.
     */
    WARN("WARN", "WARN ^", "The effect happens, but a remote server may correct, log or flag it."),

    /**
     * No effect on a remote server: the server is authoritative and overwrites
     * the client state. This is NOT "risky but working" - it is "does not work
     * there", and the badge must not be confused with WARN.
     */
    SERVER_VALIDATED("SERVER-VALIDATED", "LOCK", "No effect on a remote server: the server is authoritative and overwrites it."),

    /** Only works while the toolkit mod is installed (e.g. a toolkit-owned file). */
    MOD_DEPENDENT("MOD-DEPENDENT", "MOD", "Only works while the toolkit mod is installed."),

    /**
     * A prediction whose input data is not on this client. This is not a
     * warning and not a failure: it is the honest "I cannot see the inputs"
     * state, and the UI must name the missing input instead of showing a
     * guessed value. Only {@link Capability#PREDICT} can reach it.
     */
    UNAVAILABLE("UNAVAILABLE", "NO DATA", "Not shown: the data the replay needs is not on this client. Nothing is guessed.");

    private final String label;
    private final String compact;
    private final String tooltip;

    Badge(String label, String compact, String tooltip) {
        this.label = label;
        this.compact = compact;
        this.tooltip = tooltip;
    }

    /**
     * The single source of truth for a MODIFY rule's badge. It is derived from
     * where the effect actually reaches, so a rule cannot promise "risky but
     * functional" while its own target says the server overwrites it:
     *
     * <ul>
     *   <li>{@link Reach#SERVER_VALIDATED} → {@link #SERVER_VALIDATED} (LOCK: no
     *       remote effect);</li>
     *   <li>{@link Reach#PARTIAL_ON_SERVERS} → {@link #WARN} (effect happens, may
     *       be corrected/flagged);</li>
     *   <li>{@link Reach#SINGLEPLAYER} and {@link Reach#LOCAL_ONLY_RENDER} →
     *       {@link #OK} (effective locally, no remote promise).</li>
     * </ul>
     *
     * <p>A genuine exception needs the rule to override this deliberately, with
     * a written justification next to the call. There are none today.
     */
    public static Badge derive(Reach reach) {
        return derive(reach, Capability.MODIFY);
    }

    /**
     * Capability-aware derivation: the badge for a rule declares which class of
     * capability it is, and the mapping for that class is the only mapping.
     * {@link Capability#MODIFY} keeps the {@link Reach} mapping above;
     * {@link Capability#PREDICT} has no reach at all (a prediction changes
     * nothing and reaches nowhere), so asking for it here is a programming
     * error - use {@link #derive(DataScope)} for predictions instead. That
     * refusal is what keeps a prediction from ever borrowing a modify badge.
     */
    public static Badge derive(Reach reach, Capability capability) {
        if (reach == null) {
            throw new IllegalArgumentException("a capability must declare its reach before a badge can be derived");
        }
        if (capability == null) {
            throw new IllegalArgumentException("a capability must declare its class before a badge can be derived");
        }
        if (capability == Capability.PREDICT) {
            throw new IllegalArgumentException(
                    "PREDICT has no reach: a prediction changes nothing, so derive its badge from DataScope");
        }
        return switch (reach) {
            case SERVER_VALIDATED -> SERVER_VALIDATED;
            case PARTIAL_ON_SERVERS -> WARN;
            case SINGLEPLAYER, LOCAL_ONLY_RENDER -> OK;
        };
    }

    /**
     * The single source of truth for a {@link Capability#PREDICT} badge: a
     * prediction is a promise about its INPUTS, not about a server. Present data
     * (client memory, the integrated server in this process, or a value the
     * protocol syncs) makes the replay exact, so the badge is {@link #OK};
     * remote-only or absent data means no value is shown, so the badge is
     * {@link #UNAVAILABLE}. It deliberately never returns {@link #WARN} or
     * {@link #SERVER_VALIDATED}: a prediction is not partially effective and
     * the server never "corrects" it.
     */
    public static Badge derive(DataScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("a prediction must declare its data scope before a badge can be derived");
        }
        return scope.present() ? OK : UNAVAILABLE;
    }

    /** Full badge name, as used in the documentation and the report. */
    public String label() {
        return this.label;
    }

    /** Short form used in the narrow GUI column. */
    public String compact() {
        return this.compact;
    }

    /** One line explaining the promise the badge makes. */
    public String tooltip() {
        return this.tooltip;
    }

    /**
     * Translation key of this badge. The GUI resolves the label and the promise
     * through this key; the English accessors above stay the stable tokens the
     * offline proofs assert on ({@code LOCK}, {@code WARN ^}, {@code NO DATA}).
     */
    public String key() {
        return "toolkit.badge." + name().toLowerCase(java.util.Locale.ROOT);
    }
}
