package dev.toolkit.core.rules;

/**
 * Optional non-attribute work a rule needs (ability flags, per-tick actions).
 *
 * <p>All three hooks must be safe to call repeatedly: {@code activate} is called
 * again after a respawn/world join, and {@code deactivate} is called even for a
 * rule that was never successfully activated.
 */
public interface RuleBehavior {

    default void activate(RuleEnvironment environment) {}

    default void deactivate(RuleEnvironment environment) {}

    default void tick(RuleEnvironment environment) {}
}
