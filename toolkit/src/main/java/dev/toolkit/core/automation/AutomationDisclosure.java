package dev.toolkit.core.automation;

import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.Reach;

/**
 * The product's capability statement, kept in one place so the UI, the docs and
 * the proof all quote the same words.
 *
 * <p>The badge is not hand-picked: it is {@link Badge#derive(Reach)} of the real
 * reach. Automation is client-side input generation; a remote server validates
 * movement and block breaking itself, so the remote promise is LOCK ("no effect
 * remotely"), never WARN.
 */
public final class AutomationDisclosure {

    public static final String REMOTE_NOTE =
            "server validates movement and breaking; automation does not work there";

    public static final String REMOTE_LONG =
            "A remote server validates movement and block breaking itself. On such a server this"
                    + " automation has no effect (LOCK): the server may reject or correct it, and using"
                    + " it there may get the account flagged. It is for your own world or a server you"
                    + " host. Nothing here hides activity from a server operator.";

    public static final String CONSENT_SENTENCE =
            "Automation turns my own key presses into movement and block breaking in my own world or"
                    + " a server I host; a remote server validates movement and breaking itself, so it"
                    + " does not work there, and nothing here hides activity from the server operator.";

    public static final String SHAPING_NOTE =
            "Smoothing changes how the generated input looks and feels. It does NOT make automation"
                    + " undetectable on a remote server; the server validates movement regardless, and"
                    + " using automation there may get an account flagged.";

    private AutomationDisclosure() {}

    /** Always derived from the same reach classification the rules use. */
    public static Badge badge() {
        return Badge.derive(Reach.SERVER_VALIDATED);
    }

    /** Physics tuning is a local/integrated-server effect; no remote promise. */
    public static Badge physicsBadge() {
        return Badge.derive(Reach.SINGLEPLAYER);
    }

    public static Reach physicsReach() {
        return Reach.SINGLEPLAYER;
    }

    public static Reach reach() {
        return Reach.SERVER_VALIDATED;
    }

    public static String compactBadge() {
        return badge().compact();
    }

    public static String badgeLabel() {
        return badge().label();
    }
}
