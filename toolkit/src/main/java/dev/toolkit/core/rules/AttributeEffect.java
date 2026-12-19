package dev.toolkit.core.rules;

/**
 * One attribute modifier a rule owns, addressed by a logical attribute key
 * (for example {@code movement_speed}) so this type stays game-agnostic.
 *
 * <p>{@code modifierId} is the stable identity used to add and remove the
 * modifier. Applying the same effect twice must update the same modifier; that
 * is what makes {@link RuleEngine} idempotent and makes clear restore the base
 * value instead of leaving a duplicate modifier behind.
 */
public record AttributeEffect(
        String attribute,
        String modifierId,
        double amount,
        ModifierOperation operation) {

    public AttributeEffect {
        if (attribute == null || attribute.isBlank()) {
            throw new IllegalArgumentException("attribute key is required");
        }
        if (modifierId == null || modifierId.isBlank()) {
            throw new IllegalArgumentException("modifierId is required");
        }
    }
}
