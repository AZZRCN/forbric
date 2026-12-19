package dev.toolkit.client;

import dev.toolkit.core.automation.TaskStatus;
import dev.toolkit.core.predict.PredictionStatus;
import dev.toolkit.core.rules.Badge;

/**
 * The one palette for status colour in the toolkit UI.
 *
 * <p>Colour is an <b>additional</b> channel: every badge and status keeps its
 * exact words ({@code OK}, {@code WARN ^}, {@code LOCK}, {@code MOD},
 * {@code NO DATA}, {@code SUCCEEDED}, ...), so the same information is readable
 * when colour is not. The tests and documentation assert on the words, never on
 * the colour.
 *
 * <p>The values are chosen for the vanilla dark GUI background and remain
 * legible at GUI scale 2 and 3; they are high-luminance and are never the only
 * distinction between two states.
 */
public final class UiColors {

    /** Fully effective / success / clean. */
    public static final int OK = 0xFF63E663;
    /** The effect happens but a remote server may correct or flag it. */
    public static final int WARN = 0xFFFFC247;
    /** No remote effect (LOCK) or a refused/failed operation. */
    public static final int LOCK = 0xFFFF6E6E;
    /** Requires the toolkit mod; informational capability class. */
    public static final int MOD = 0xFF6FB8FF;
    /** Data absent (NO DATA / UNAVAILABLE); never a guess. */
    public static final int NO_DATA = 0xFFA6A6A6;
    /** Ordinary readable text. */
    public static final int NEUTRAL = 0xFFB8C4D8;
    /** Secondary text. */
    public static final int MUTED = 0xFF909090;
    /** Headings and selection. */
    public static final int HEADING = 0xFFFFD060;

    private UiColors() {}

    /** The badge palette. The badge token itself is unchanged. */
    public static int badge(Badge badge) {
        if (badge == null) {
            return NO_DATA;
        }
        return switch (badge) {
            case OK -> OK;
            case WARN -> WARN;
            case SERVER_VALIDATED -> LOCK;
            case MOD_DEPENDENT -> MOD;
            case UNAVAILABLE -> NO_DATA;
        };
    }

    /** Prediction availability: exact is green, absent input is grey. */
    public static int prediction(PredictionStatus status) {
        return status == PredictionStatus.EXACT ? OK : NO_DATA;
    }

    /** Server-data presence: present green, absent grey. */
    public static int presence(boolean present) {
        return present ? OK : NO_DATA;
    }

    /** A restore/diff outcome: exact or clean is green, partial is amber. */
    public static int result(boolean exact) {
        return exact ? OK : WARN;
    }

    /** A generic operation result: success green, failure red. */
    public static int status(boolean success) {
        return success ? OK : LOCK;
    }

    /** Task history colours. Cancelled is grey (not an error); timeout is amber. */
    public static int task(TaskStatus status) {
        if (status == null) {
            return NO_DATA;
        }
        return switch (status) {
            case SUCCEEDED -> OK;
            case FAILED, REFUSED -> LOCK;
            case CANCELLED -> NO_DATA;
            case TIMED_OUT -> WARN;
            case PENDING, RUNNING -> NEUTRAL;
        };
    }

    /** Reload outcome: a full reload is neutral, targeted is green, fallback amber. */
    public enum ReloadKind { FULL, TARGETED, FALLBACK }

    public static int reload(ReloadKind kind) {
        if (kind == null) {
            return NO_DATA;
        }
        return switch (kind) {
            case FULL -> NEUTRAL;
            case TARGETED -> OK;
            case FALLBACK -> WARN;
        };
    }
}
