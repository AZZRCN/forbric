package dev.toolkit.core.predict;

import java.util.Objects;

/**
 * One enchantment that an offer would apply, as text: the registry id, the
 * display name the game itself renders, and the level. Kept game-free so the
 * model can be tested offline.
 */
public record EnchantEntry(String id, String name, int level) {

    public EnchantEntry {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        if (level < 1) {
            throw new IllegalArgumentException("an enchantment level is at least 1: " + level);
        }
    }

    public String label() {
        return this.name + " " + roman(this.level) + "  (" + this.id + ")";
    }

    /** The game's own "Sharpness III" convention; no library is involved. */
    public static String roman(int level) {
        return switch (level) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            case 6 -> "VI";
            case 7 -> "VII";
            case 8 -> "VIII";
            case 9 -> "IX";
            case 10 -> "X";
            default -> Integer.toString(level);
        };
    }
}
