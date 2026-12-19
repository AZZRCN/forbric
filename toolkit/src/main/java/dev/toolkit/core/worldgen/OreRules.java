package dev.toolkit.core.worldgen;

import java.util.List;

/**
 * Which block ids count as an ore for the locally replayed chunk and for the
 * overlay. This is deliberately a pure id test so the classification is
 * testable offline without a registry or a game.
 *
 * <p>The rule is the vanilla naming convention: a path ending in {@code _ore}
 * (including the {@code deepslate_*} variants) or equal to
 * {@code ancient_debris}. Raw blocks, ingot blocks and other "ore-looking"
 * blocks are not ores - a chunk's actual ore generation is the ores, not the
 * player's storage.
 */
public final class OreRules {

    /** Every id this table can name, for the tests and for the legend. */
    public static final List<String> EXAMPLES = List.of(
            "minecraft:coal_ore",
            "minecraft:deepslate_coal_ore",
            "minecraft:iron_ore",
            "minecraft:deepslate_iron_ore",
            "minecraft:copper_ore",
            "minecraft:deepslate_copper_ore",
            "minecraft:gold_ore",
            "minecraft:deepslate_gold_ore",
            "minecraft:redstone_ore",
            "minecraft:deepslate_redstone_ore",
            "minecraft:lapis_ore",
            "minecraft:deepslate_lapis_ore",
            "minecraft:diamond_ore",
            "minecraft:deepslate_diamond_ore",
            "minecraft:emerald_ore",
            "minecraft:deepslate_emerald_ore",
            "minecraft:nether_gold_ore",
            "minecraft:nether_quartz_ore",
            "minecraft:ancient_debris");

    private OreRules() {}

    /** @param blockId a registry id string such as {@code minecraft:deepslate_iron_ore}. */
    public static boolean isOreId(String blockId) {
        if (blockId == null) {
            return false;
        }
        int colon = blockId.indexOf(':');
        String path = colon >= 0 ? blockId.substring(colon + 1) : blockId;
        return path.equals("ancient_debris") || path.endsWith("_ore");
    }

    /** The short display name (no namespace) of an ore id. */
    public static String shortName(String blockId) {
        int colon = blockId.indexOf(':');
        return colon >= 0 ? blockId.substring(colon + 1) : blockId;
    }
}
