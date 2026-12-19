package dev.toolkit.core.rules;

import java.util.List;
import java.util.Objects;

/**
 * A named rule: what it does, what happens on a remote server, how it reaches,
 * its severity badge, the effects it owns, and its runtime enabled state.
 *
 * <p>Rules are data objects; the engine applies and clears them. A rule never
 * writes the world directly. Attribute effects go through
 * {@link RuleEnvironment}, and the render/interaction hooks are implementations
 * of {@link RuleBehavior} that the client attaches to the rule with the same id.
 */
public final class Rule {

    private final String id;
    private final String title;
    private final String description;
    private final String remoteNote;
    private final Badge badge;
    private final Capability capability;
    private final Reach reach;
    private final List<AttributeEffect> attributes;
    private final String flag;
    private RuleBehavior behavior;
    private boolean enabled;

    public Rule(String id, String title, String description, String remoteNote,
            Reach reach, List<AttributeEffect> attributes, String flag) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9-]*")) {
            throw new IllegalArgumentException("rule id must be kebab-case: " + id);
        }
        this.id = id;
        this.title = Objects.requireNonNull(title, "title");
        this.description = Objects.requireNonNull(description, "description");
        this.remoteNote = Objects.requireNonNull(remoteNote, "remoteNote");
        this.reach = Objects.requireNonNull(reach, "reach");
        // Every rule in this catalog is a modification: it writes state through
        // the engine. The capability class is therefore explicit, and the badge
        // is derived from both axes (Capability.MODIFY keeps the Reach mapping).
        this.capability = Capability.MODIFY;
        // Derived, never hand-picked: the badge must agree with where the effect
        // actually reaches. See Badge.derive for the mapping.
        this.badge = Badge.derive(reach, this.capability);
        this.attributes = List.copyOf(attributes);
        this.flag = flag;
    }

    public String id() {
        return this.id;
    }

    public String title() {
        return this.title;
    }

    /** One line: what this rule does. */
    public String description() {
        return this.description;
    }

    /** One line: what happens to this rule on a REMOTE server. */
    public String remoteNote() {
        return this.remoteNote;
    }

    public Badge badge() {
        return this.badge;
    }

    /** The class of capability this rule exercises: always {@link Capability#MODIFY}. */
    public Capability capability() {
        return this.capability;
    }

    public Reach reach() {
        return this.reach;
    }

    public List<AttributeEffect> attributes() {
        return this.attributes;
    }

    /** The runtime flag this rule raises while enabled, or {@code null}. */
    public String flag() {
        return this.flag;
    }

    public boolean enabled() {
        return this.enabled;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public RuleBehavior behavior() {
        return this.behavior;
    }

    /** Attaches the client-side behaviour for this rule (null for attribute-only rules). */
    public Rule withBehavior(RuleBehavior behavior) {
        this.behavior = behavior;
        return this;
    }
}
