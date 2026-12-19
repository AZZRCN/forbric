package dev.toolkit.core.predict;

import java.util.Objects;

/**
 * One predicted container slot: the item id and the stack count, at the slot the
 * game's own fill would place it. Slot order is part of the prediction because
 * {@code LootTable.fill} shuffles the generated stacks into the free slots with
 * the same seeded RNG.
 */
public record LootItem(int slot, String itemId, int count) implements Comparable<LootItem> {

    public LootItem {
        Objects.requireNonNull(itemId, "itemId");
        if (count <= 0) {
            throw new IllegalArgumentException("a predicted stack must have a positive count: " + count);
        }
    }

    /** "minecraft:diamond x 3". */
    public String label() {
        return this.itemId + " x " + this.count;
    }

    @Override
    public int compareTo(LootItem other) {
        return Integer.compare(this.slot, other.slot);
    }
}
