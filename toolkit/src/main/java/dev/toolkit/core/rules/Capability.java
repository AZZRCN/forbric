package dev.toolkit.core.rules;

/**
 * The class of a capability: what the toolkit can do with it, which decides the
 * axis its severity badge is derived from.
 *
 * <p>This exists because a modification and a prediction make different
 * promises. A {@link #MODIFY} capability changes live state, so its badge is
 * derived from {@link Reach} - where the change actually reaches (see
 * {@link Badge#derive(Reach, Capability)}). A {@link #PREDICT} capability is
 * pure computation: it changes nothing, sends nothing and can never be
 * "corrected" by a server, so "the server ignores it" is not its failure mode.
 * Its failure mode is <b>missing input data</b>, so its badge is derived from
 * {@link DataScope} - where the data the replay needs actually lives (see
 * {@link Badge#derive(DataScope)}).
 *
 * <p>Keeping the two axes in the same {@link Badge} derivation keeps the badge
 * a single source of truth: no caller hand-picks a badge, and a rule or a
 * prediction cannot claim a promise its own data does not support.
 */
public enum Capability {

    /** Writes state (attributes, flags, world fields); badge axis is {@link Reach}. */
    MODIFY("MODIFY", "changes live state; the badge follows where the change reaches"),

    /** Computes a result from state already present; badge axis is {@link DataScope}. */
    PREDICT("PREDICT", "pure computation over state the client already holds; the badge follows whether that data is present");

    private final String label;
    private final String summary;

    Capability(String label, String summary) {
        this.label = label;
        this.summary = summary;
    }

    public String label() {
        return this.label;
    }

    public String summary() {
        return this.summary;
    }
}
