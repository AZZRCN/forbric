package dev.toolkit.core.item;

import java.util.ArrayList;
import java.util.List;

/**
 * Which stack the item workshop is editing, as a value that can be validated
 * offline and carried between the inventory screen and the workshop.
 *
 * <p>{@link Kind#HOTBAR} addresses the player's selected hotbar range (0..8,
 * the {@code Inventory} indexes). {@link Kind#MENU} addresses a slot index of
 * the currently open container menu; the client validates that index against the
 * live menu before resolving it, and the pure bounds here are the outer limit
 * (a menu with more than 256 slots is refused rather than guessed at).
 *
 * <p>A target is a <em>slot</em>, not an object: the workshop always re-reads the
 * stack from the slot, so a preset applied twice cannot act on a stale copy.
 */
public record SlotRef(Kind kind, int index) {

    public enum Kind { HOTBAR, MENU }

    public static final int HOTBAR_SIZE = 9;
    public static final int MAX_MENU_SLOTS = 256;

    public static SlotRef hotbar(int index) {
        return new SlotRef(Kind.HOTBAR, index);
    }

    public static SlotRef menu(int index) {
        return new SlotRef(Kind.MENU, index);
    }

    public List<ItemEdit.Problem> validate() {
        List<ItemEdit.Problem> problems = new ArrayList<>();
        if (this.kind == null) {
            problems.add(new ItemEdit.Problem("slot.kind", ""));
            return problems;
        }
        if (this.kind == Kind.HOTBAR) {
            if (this.index < 0 || this.index >= HOTBAR_SIZE) {
                problems.add(new ItemEdit.Problem("slot.hotbar",
                        this.index + " (0.." + (HOTBAR_SIZE - 1) + ")"));
            }
        } else if (this.index < 0 || this.index >= MAX_MENU_SLOTS) {
            problems.add(new ItemEdit.Problem("slot.menu",
                    this.index + " (0.." + (MAX_MENU_SLOTS - 1) + ")"));
        }
        return problems;
    }

    public String key() {
        return (this.kind == Kind.HOTBAR ? "hotbar:" : "menu:") + this.index;
    }

    public static SlotRef parse(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        try {
            if (trimmed.startsWith("hotbar:")) {
                return hotbar(Integer.parseInt(trimmed.substring("hotbar:".length())));
            }
            if (trimmed.startsWith("menu:")) {
                return menu(Integer.parseInt(trimmed.substring("menu:".length())));
            }
        } catch (NumberFormatException bad) {
            return null;
        }
        return null;
    }
}
