package dev.toolkit.core.rules;

import java.util.ArrayList;
import java.util.List;

/**
 * The shipped rule set. Metadata lives here (and only here) so the GUI, the
 * documentation table and the report all read the same ids, badges and reach
 * values.
 *
 * <p>The badge is NOT hand-picked: {@link Rule} derives it from the declared
 * {@link Reach} through {@link Badge#derive}. A rule whose target says the
 * server overwrites it therefore shows LOCK ("no effect remotely"), never WARN.
 *
 * <p>The client attaches behaviours by id; a rule with no behaviour is purely an
 * attribute/flag rule and is already fully described by its effects.
 */
public final class RuleCatalog {

    /** Logical attribute keys, resolved to real holders by the client environment. */
    public static final String ATTR_MOVEMENT_SPEED = "movement_speed";
    public static final String ATTR_JUMP_STRENGTH = "jump_strength";
    public static final String ATTR_STEP_HEIGHT = "step_height";
    public static final String ATTR_BLOCK_REACH = "block_interaction_range";
    public static final String ATTR_ENTITY_REACH = "entity_interaction_range";
    public static final String ATTR_BLOCK_BREAK_SPEED = "block_break_speed";

    public static final String FLAG_FREECAM = "freecam";
    public static final String FLAG_XRAY = "xray";

    private RuleCatalog() {}

    public static List<Rule> defaults() {
        List<Rule> rules = new ArrayList<>();

        // ------------------------------------------------------- movement / physics
        rules.add(new Rule("flight", "Flight",
                "Grants creative-style flight by enabling the player's may-fly and flying ability flags.",
                "A remote server owns PlayerAbilities: the client flags are ignored, so the rule simply does"
                        + " nothing there (no illegal movement is sent).",
                Reach.SINGLEPLAYER, List.of(), null));

        rules.add(new Rule("fast-movement", "Faster movement",
                "Applies a +100% movement-speed attribute modifier.",
                "The server re-simulates walking and corrects the extra distance (rubber-band); repeated use"
                        + " can be logged or flagged.",
                Reach.SERVER_VALIDATED,
                List.of(new AttributeEffect(ATTR_MOVEMENT_SPEED, "toolkit:rule_fast_movement",
                        1.0, ModifierOperation.ADD_MULTIPLIED_TOTAL)), null));

        rules.add(new Rule("high-jump", "Higher jump",
                "Applies +0.42 jump-strength (doubles the vanilla jump).",
                "Jump strength is client-predicted; the server sees a normal jump start but may correct a"
                        + " large vertical divergence.",
                Reach.PARTIAL_ON_SERVERS,
                List.of(new AttributeEffect(ATTR_JUMP_STRENGTH, "toolkit:rule_high_jump",
                        0.42, ModifierOperation.ADD_VALUE)), null));

        rules.add(new Rule("no-fall-damage", "No fall damage",
                "Cancels LivingFallEvent for the local player before fall damage is applied.",
                "Fall damage is computed server-side; the event never fires on a remote server, so the rule"
                        + " has no effect there.",
                Reach.SERVER_VALIDATED, List.of(), null));

        rules.add(new Rule("noclip", "Noclip",
                "Clears collision response on the body (noPhysics) on the client and integrated server.",
                "The server keeps collision authority and will push the body back out of blocks; movement"
                        + " through terrain is rejected/corrected and can be flagged.",
                Reach.SERVER_VALIDATED, List.of(), null));

        rules.add(new Rule("step-up", "Step up",
                "Applies +1.4 step-height, so a one-block ledge needs no jump.",
                "Step height is applied by the client's movement code; the server may accept a single step"
                        + " but correct repeated vertical drift.",
                Reach.PARTIAL_ON_SERVERS,
                List.of(new AttributeEffect(ATTR_STEP_HEIGHT, "toolkit:rule_step_up",
                        1.4, ModifierOperation.ADD_VALUE)), null));

        rules.add(new Rule("jesus", "Walk on water (Jesus)",
                "Holds the local player on a per-player water ground plane: vertical velocity is clamped,"
                        + " the body is kept at the water surface and fall distance is reset. Water physics,"
                        + " fluid state and every world block are untouched, and only the local player is affected.",
                "A remote server validates movement and owns the player's physics; it can pull the player"
                        + " back into the water, so the effect is not reliable there and is not claimed for"
                        + " remote play. Measured only in singleplayer.",
                Reach.SERVER_VALIDATED, List.of(), null));

        // ---------------------------------------------------------------- interaction
        rules.add(new Rule("long-reach", "Longer reach",
                "Applies +3.5 block and +3.5 entity interaction-range.",
                "The server checks reach with its own attributes and drops the interaction; the block or"
                        + " entity never changes there.",
                Reach.SERVER_VALIDATED,
                List.of(new AttributeEffect(ATTR_BLOCK_REACH, "toolkit:rule_long_reach_block",
                                3.5, ModifierOperation.ADD_VALUE),
                        new AttributeEffect(ATTR_ENTITY_REACH, "toolkit:rule_long_reach_entity",
                                3.5, ModifierOperation.ADD_VALUE)), null));

        rules.add(new Rule("fast-place", "Fast place",
                "Repeats the use-item action every two client ticks while the use key is held.",
                "Each placement is still a normal server-validated packet; the server may accept the higher"
                        + " rate, rate-limit it, or flag the packet pattern.",
                Reach.PARTIAL_ON_SERVERS, List.of(), null));

        rules.add(new Rule("auto-tool", "Auto tool",
                "Switches to the best hotbar tool when a block break starts.",
                "Hotbar selection is client-authoritative and syncs; it works only when the best tool is"
                        + " already in the hotbar (no inventory movement).",
                Reach.PARTIAL_ON_SERVERS, List.of(), null));

        rules.add(new Rule("instant-break", "Instant break",
                "Applies a 100x block-break-speed attribute modifier.",
                "The server tracks break progress with its own attribute values, so a break that is too fast"
                        + " is rejected or corrected and can be flagged.",
                Reach.SERVER_VALIDATED,
                List.of(new AttributeEffect(ATTR_BLOCK_BREAK_SPEED, "toolkit:rule_instant_break",
                        99.0, ModifierOperation.ADD_MULTIPLIED_TOTAL)), null));

        // -------------------------------------------------------------------- render
        rules.add(new Rule("freecam", "Freecam",
                "Moves the camera six blocks ahead of the body without moving the body.",
                "Render-only: no packet leaves the client, so it behaves the same on every server and cannot"
                        + " be corrected. The player body (and its collision) is untouched.",
                Reach.LOCAL_ONLY_RENDER, List.of(), FLAG_FREECAM));

        rules.add(new Rule("x-ray", "X-ray / block ESP",
                "Hides every block that is not an ore, container or spawner when chunks are compiled.",
                "Render-only: the server never sees the change, and world data and collision are untouched.",
                Reach.LOCAL_ONLY_RENDER, List.of(), FLAG_XRAY));

        return rules;
    }
}
