package dev.toolkit.core.predict;

import dev.toolkit.core.rules.DataScope;

import java.util.Objects;

/**
 * One seed value and where it came from. The prediction layer never invents a
 * seed: every replay is anchored to a value that was read from a live object,
 * and the UI prints this record verbatim so a reader can check the source.
 *
 * @param kind     human name of the seed (e.g. "player enchantment seed")
 * @param value    the exact 64/32-bit seed value read
 * @param scope    where that value lives from this client's point of view
 * @param location the concrete object it was read from
 */
public record SeedSource(String kind, long value, DataScope scope, String location) {

    public static final String WORLD_SEED = "world seed";
    public static final String PLAYER_ENCHANTMENT_SEED = "player enchantment seed";
    public static final String MENU_ENCHANTMENT_SEED = "enchanting-menu enchantment seed";
    public static final String CONTAINER_LOOT_SEED = "container lootTableSeed";
    public static final String LEVEL_RANDOM = "level RandomSource state";

    public SeedSource {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(location, "location");
    }

    /** Decimal and hex, because a seed is read as a long and printed for a human. */
    public String valueText() {
        return this.value + " (0x" + Long.toHexString(this.value).toUpperCase() + ")";
    }

    /** One line: what the seed is, its value, and the object it came from. */
    public String describe() {
        return this.kind + " = " + valueText() + "  source: " + this.location;
    }

    /**
     * Translation key for the human name of this seed. The GUI resolves it; the
     * stable English {@link #kind} string above stays the value the model and the
     * proof logs carry. An unknown kind falls back to the raw name through
     * {@code toolkit.seed.other}.
     */
    public String kindKey() {
        if (WORLD_SEED.equals(this.kind)) {
            return "toolkit.seed.world";
        }
        if (PLAYER_ENCHANTMENT_SEED.equals(this.kind)) {
            return "toolkit.seed.player_enchantment";
        }
        if (MENU_ENCHANTMENT_SEED.equals(this.kind)) {
            return "toolkit.seed.menu_enchantment";
        }
        if (CONTAINER_LOOT_SEED.equals(this.kind)) {
            return "toolkit.seed.container_loot";
        }
        if (LEVEL_RANDOM.equals(this.kind)) {
            return "toolkit.seed.level_random";
        }
        return "toolkit.seed.other";
    }
}
