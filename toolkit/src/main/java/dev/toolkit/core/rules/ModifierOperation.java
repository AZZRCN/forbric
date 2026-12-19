package dev.toolkit.core.rules;

/**
 * The three attribute-modifier operations, mirrored here so the rules core has
 * no Minecraft dependency. The client environment maps them onto the game's own
 * {@code AttributeModifier.Operation}.
 */
public enum ModifierOperation {
    ADD_VALUE,
    ADD_MULTIPLIED_BASE,
    ADD_MULTIPLIED_TOTAL
}
