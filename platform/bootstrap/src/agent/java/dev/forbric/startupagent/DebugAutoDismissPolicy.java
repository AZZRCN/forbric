package dev.forbric.startupagent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The decision policy of the debug auto-dismisser, kept pure so it can be tested without a game.
 *
 * <p>The owner's rule is: <b>no non-official (mod-authored) screen may block world entry</b>.
 * "Non-official" is a package test ({@code net.minecraft.*} is vanilla), never a mod name, a
 * screen class or a world. The policy then makes one of four decisions:
 *
 * <ol>
 *   <li><b>VANILLA</b> - the class is {@code net.minecraft.*}. Never touched. A real vanilla
 *       error (for example {@code DatapackLoadFailureScreen}) must stay visible, because
 *       swallowing it would hide a genuine problem.</li>
 *   <li><b>SUPPRESS</b> - a <i>pure confirmation</i>: at least one positive-labelled button, no
 *       text-input widget, no selection list, and no evidence that the prompt guards a world
 *       mutation. Dropping the screen at {@code setScreen} is the owner's "do not let it block
 *       world entry at the root" behaviour.</li>
 *   <li><b>ANSWER</b> - a confirmation whose positive button would run a side effect that must
 *       happen (apply fixes, migrate, convert, create a backup...). Suppressing it would skip
 *       that work and could leave the world with mismatched data, so the positive button is
 *       pressed and the mod's own follow-up runs. This is the conservative branch: it is chosen
 *       whenever the screen text/buttons mention a mutating action.</li>
 *   <li><b>LEFT</b> - no positive button, a text box, or a selection list. A screen that needs a
 *       human answer must stay visible, not be silently skipped.</li>
 * </ol>
 *
 * <p>Positive labels are matched case-insensitively on the rendered text, in priority order.
 * Destructive and exit labels are never pressed: the task is "accept a warning", never "commit a
 * destructive change" and never "quit the world".
 */
final class DebugAutoDismissPolicy {

    /**
     * Preferred positive buttons, most specific/least destructive first. This is the exact order
     * the owner specified; a screen that offers several gets the first one present.
     */
    static final List<String> POSITIVE_PRIORITY = List.of(
            "Proceed", "Continue", "Yes", "Ok", "OK", "Safe Mode", "Apply Fixes",
            "Confirm", "Accept", "I understand", "Got it");

    /**
     * Stronger action labels tried when the SAME screen fingerprint comes back after the safe
     * positive was already pressed. Order is the owner's: an explicit fix/migrate action first,
     * the backup action last (a backup alone does not apply the fix).
     */
    static final List<String> ACTION_PRIORITY = List.of(
            "Apply Fixes", "Fix", "Repair", "Migrate", "Convert", "Create Backup");

    /**
     * Labels that are never pressed. Substring match is deliberately broad: a button whose label
     * mentions any of these is treated as destructive/exit even if it also says "Continue".
     */
    static final List<String> NEVER_PRESS = List.of(
            "cancel", "close", "back", "quit", "delete", "remove", "never", "don't", "do not",
            "erase", "reset", "format", "discard", "overwrite", "destroy", "abandon",
            "uninstall", "wipe", "clear world");

    /**
     * Word-boundary form of {@link #NEVER_PRESS}. A substring test would be wrong here: "back" is
     * a never-press label, but "Create Backup" is a legitimate last-resort action and contains
     * "back". Matching on word boundaries keeps both rules true.
     */
    private static final List<Pattern> NEVER_PRESS_PATTERNS = buildNeverPressPatterns();

    private static List<Pattern> buildNeverPressPatterns() {
        List<Pattern> patterns = new ArrayList<>();
        for (String word : NEVER_PRESS) {
            patterns.add(Pattern.compile("(?<![a-z0-9])" + Pattern.quote(word) + "(?![a-z0-9])"));
        }
        return List.copyOf(patterns);
    }

    /**
     * Evidence that the prompt guards an action which mutates the world (or its on-disk data).
     * A hit means the positive button must actually run, so the screen is ANSWERED, not
     * suppressed. These are action words, not mod names or screen names.
     */
    static final List<String> SIDE_EFFECT_EVIDENCE = List.of(
            "apply fix", "apply the fix", "apply patch", "apply the patch", "apply change",
            "apply the change", "apply the changes", "applying the changes", "migrate",
            "convert", "repair", "upgrade the world", "update the world",
            "create backup", "create a backup", "make a backup", "backup before",
            "change the world", "change your world");

    enum Outcome {
        VANILLA,
        SUPPRESS,
        ANSWER,
        LEFT_NO_POSITIVE,
        LEFT_NEEDS_INPUT
    }

    /** The structural facts about one live screen that the policy is allowed to use. */
    static final class Facts {
        final String className;
        final String title;
        final List<String> texts;
        final List<String> buttonLabels;
        final boolean hasTextInput;
        final boolean hasSelectionList;

        Facts(String className, String title, List<String> texts, List<String> buttonLabels,
              boolean hasTextInput, boolean hasSelectionList) {
            this.className = className == null ? "" : className;
            this.title = title == null ? "" : title;
            this.texts = texts == null ? List.of() : texts;
            this.buttonLabels = buttonLabels == null ? List.of() : buttonLabels;
            this.hasTextInput = hasTextInput;
            this.hasSelectionList = hasSelectionList;
        }
    }

    /** The policy's answer, including the label to press and the evidence for the log line. */
    static final class Decision {
        final Outcome outcome;
        final String buttonLabel;
        final String reason;
        final String evidence;

        Decision(Outcome outcome, String buttonLabel, String reason, String evidence) {
            this.outcome = outcome;
            this.buttonLabel = buttonLabel;
            this.reason = reason;
            this.evidence = evidence;
        }
    }

    /**
     * Why an already-decided dismissal must be abandoned, or {@code null} when it may proceed.
     *
     * <p>This is the safety net between "the screen was read and a button was chosen" and "the
     * button was actually pressed". A screen can be replaced, re-laid-out or lose the button in
     * that gap; clicking the remembered widget anyway would press something the driver cannot
     * vouch for. The rule is: abandon, log, and do NOT retry - the screen stays up, visible.
     *
     * @param screenStillCurrent false when the gui's current screen is no longer the one that was
     *                           classified
     * @param expectedFingerprint the fingerprint the decision was made from
     * @param freshFingerprint    the fingerprint read immediately before the click
     * @param buttonLabel         the label chosen by the policy
     * @param freshButtonLabels   the labels read immediately before the click
     * @param clickAccepted       whether the click was consumed; ignored for the pre-click checks
     * @return one of {@code screen-changed}, {@code button-vanished}, {@code click-refused}, or
     *         {@code null}
     */
    static String abandonmentReason(boolean screenStillCurrent, String expectedFingerprint,
                                    String freshFingerprint, String buttonLabel,
                                    List<String> freshButtonLabels, boolean clickAccepted) {
        if (!screenStillCurrent) {
            return "screen-changed";
        }
        if (expectedFingerprint != null && !expectedFingerprint.equals(freshFingerprint)) {
            return "screen-changed";
        }
        boolean present = false;
        if (buttonLabel != null && freshButtonLabels != null) {
            for (String label : freshButtonLabels) {
                if (label != null && label.trim().equalsIgnoreCase(buttonLabel.trim())) {
                    present = true;
                    break;
                }
            }
        }
        if (!present) {
            return "button-vanished";
        }
        if (!clickAccepted) {
            return "click-refused";
        }
        return null;
    }

    /** What to do on the Nth appearance of the same screen fingerprint. */
    enum Escalation {
        /** First appearance: press the safe positive. */
        SAFE_POSITIVE,
        /** Same fingerprint came back: press the action button (or enable its toggle, then submit). */
        ESCALATE_ACTION,
        /** Third appearance: stop acting, leave the screen visible and log loudly. */
        LOOP_BREAK
    }

    /**
     * The escalation sequence, kept pure so it is testable offline: first = safe positive,
     * second = action, third = loop break. Never unbounded retries.
     */
    static Escalation escalationFor(int priorAttemptsOnFingerprint) {
        if (priorAttemptsOnFingerprint <= 0) {
            return Escalation.SAFE_POSITIVE;
        }
        if (priorAttemptsOnFingerprint == 1) {
            return Escalation.ESCALATE_ACTION;
        }
        return Escalation.LOOP_BREAK;
    }

    /** The first action label present on the screen, in {@link #ACTION_PRIORITY} order; or null. */
    static String chooseAction(List<String> buttonLabels) {
        if (buttonLabels == null) {
            return null;
        }
        for (String preferred : ACTION_PRIORITY) {
            for (String label : buttonLabels) {
                if (label != null && label.trim().equalsIgnoreCase(preferred)
                        && !isNeverPressed(label)) {
                    return label;
                }
            }
        }
        return null;
    }

    private DebugAutoDismissPolicy() {}

    static boolean isVanilla(String className) {
        return className != null && className.startsWith("net.minecraft.");
    }

    /** True when a label is an exit/destructive label and must never be pressed. */
    static boolean isNeverPressed(String label) {
        if (label == null || label.isBlank()) {
            return false;
        }
        String lower = label.toLowerCase(Locale.ROOT);
        for (Pattern pattern : NEVER_PRESS_PATTERNS) {
            if (pattern.matcher(lower).find()) {
                return true;
            }
        }
        return false;
    }

    /** The first positive label present on the screen, in priority order; null if none. */
    static String choosePositive(List<String> buttonLabels) {
        for (String preferred : POSITIVE_PRIORITY) {
            for (String label : buttonLabels) {
                if (label != null && label.trim().equalsIgnoreCase(preferred)
                        && !isNeverPressed(label)) {
                    return label;
                }
            }
        }
        return null;
    }

    /** The first side-effect token present in the visible text, or null. */
    static String sideEffectEvidence(Facts facts) {
        List<String> haystack = new ArrayList<>();
        haystack.add(facts.title);
        haystack.addAll(facts.texts);
        haystack.addAll(facts.buttonLabels);
        String joined = String.join("\n", haystack).toLowerCase(Locale.ROOT);
        for (String token : SIDE_EFFECT_EVIDENCE) {
            if (joined.contains(token)) {
                return token;
            }
        }
        return null;
    }

    /**
     * Decides what to do with one screen. Pure: the same facts always produce the same decision,
     * which is what makes the policy testable without launching a game.
     */
    static Decision decide(Facts facts) {
        if (isVanilla(facts.className)) {
            return new Decision(Outcome.VANILLA, null, "vanilla-screen", null);
        }
        String positive = choosePositive(facts.buttonLabels);
        if (positive == null) {
            return new Decision(Outcome.LEFT_NO_POSITIVE, null, "no-positive-button", null);
        }
        if (facts.hasTextInput) {
            return new Decision(Outcome.LEFT_NEEDS_INPUT, null, "text-input", null);
        }
        if (facts.hasSelectionList) {
            return new Decision(Outcome.LEFT_NEEDS_INPUT, null, "selection-list", null);
        }
        String evidence = sideEffectEvidence(facts);
        if (evidence != null) {
            // The evidence says a mutating action must run. Press the button whose label NAMES
            // that action when the screen offers one: a generic positive such as "Proceed"
            // continues WITHOUT applying the fix, so answering with it contradicts the very
            // evidence that put us in this branch (measured 2026-12-18 on bclib's
            // ConfirmFixScreen: DECISION button=Proceed reason=side-effect-must-run
            // evidence="apply fix" - the screen then came back because nothing had been fixed).
            // "Proceed" is only the fallback for a screen with no action-labelled button.
            String action = chooseAction(facts.buttonLabels);
            String chosen = action != null ? action : positive;
            return new Decision(Outcome.ANSWER, chosen, "side-effect-must-run", evidence);
        }
        return new Decision(Outcome.SUPPRESS, positive, "pure-confirmation-no-input", null);
    }
}
