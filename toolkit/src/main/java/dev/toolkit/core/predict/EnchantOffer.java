package dev.toolkit.core.predict;

import java.util.List;
import java.util.Objects;

/**
 * What one of the three enchanting-table slots would do: the synced cost, the
 * full list the game's own offer calculation returns (not just the one
 * enchantment the rune clue names), and whether the replay reproduced the
 * server's synced clue.
 *
 * <p>The clue check is the honesty mechanism: the server sends the clue from the
 * same RNG stream, so if the replay's clue does not match it, the replay is not
 * the server's computation and the prediction is marked unavailable instead of
 * being shown as fact.
 *
 * @param slot      0..2
 * @param cost      the synced experience cost; 0 means the slot is disabled
 * @param entries   every enchantment the offer would apply
 * @param clue      the clue text if the replay reproduced the synced clue
 * @param clueState one of "matched", "no-clue", "mismatch"
 */
public record EnchantOffer(int slot, int cost, List<EnchantEntry> entries, String clue, String clueState) {

    public static final String MATCHED = "matched";
    public static final String NO_CLUE = "no-clue";
    public static final String MISMATCH = "mismatch";

    public EnchantOffer {
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(clue, "clue");
        Objects.requireNonNull(clueState, "clueState");
        entries = List.copyOf(entries);
    }

    public boolean clueMatched() {
        return MATCHED.equals(this.clueState) || NO_CLUE.equals(this.clueState);
    }

    /** One line per slot, the format the screen and the log use. */
    public String label() {
        StringBuilder text = new StringBuilder("slot ").append(this.slot + 1);
        if (this.cost <= 0) {
            return text.append(": disabled (cost 0)").toString();
        }
        text.append(" (cost ").append(this.cost).append("): ");
        if (this.entries.isEmpty()) {
            text.append("no enchantment (the game's list is empty)");
        } else {
            for (int i = 0; i < this.entries.size(); i++) {
                if (i > 0) {
                    text.append(", ");
                }
                text.append(this.entries.get(i).label());
            }
        }
        if (!this.clue.isEmpty()) {
            text.append("  clue: ").append(this.clue)
                    .append(MATCHED.equals(this.clueState) ? " (matches the synced clue)" : " (does NOT match)");
        }
        return text.toString();
    }
}
