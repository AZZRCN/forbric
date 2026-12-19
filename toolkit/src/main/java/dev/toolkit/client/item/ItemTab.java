package dev.toolkit.client.item;

import dev.toolkit.client.I18n;
import dev.toolkit.client.UiColors;
import dev.toolkit.core.item.SlotRef;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The editor's Item tab: the discoverable entry point to the workshop.
 *
 * <p>It exists so the workshop is reachable from the existing GUI (a tab, not a
 * key nobody knows) and so the player can pick a hotbar slot directly. The
 * actual editing surface is {@link ItemWorkshopScreen}; this tab never edits,
 * which keeps one write path.
 */
public final class ItemTab {

    private final Screen owner;
    private final Minecraft minecraft;
    private final Font font;
    private final List<AbstractWidget> widgets = new ArrayList<>();

    private int width;
    private int height;
    private int contentTop = 26;
    private String status = I18n.s("toolkit.item.tab.status");

    public ItemTab(Screen owner, Minecraft minecraft) {
        this.owner = owner;
        this.minecraft = minecraft;
        this.font = minecraft.font;
    }

    public List<AbstractWidget> widgets() {
        return this.widgets;
    }

    public void init(Consumer<AbstractWidget> add, int width, int height, int contentTop) {
        this.width = width;
        this.height = height;
        this.contentTop = contentTop;
        this.widgets.clear();
        int gap = 4;
        int slotWidth = Math.max(24, (width - 20 - gap * 8) / 9);
        for (int slot = 0; slot < 9; slot++) {
            int index = slot;
            Button button = Button.builder(I18n.c("toolkit.item.hotbar.button", slot + 1),
                            b -> open(SlotRef.hotbar(index)))
                    .bounds(10 + slot * (slotWidth + gap), contentTop + 22, slotWidth, 20)
                    .build();
            add.accept(button);
            this.widgets.add(button);
        }
        Button selected = Button.builder(I18n.c("toolkit.item.open.selected"),
                        b -> open(SlotRef.hotbar(this.minecraft.player == null ? 0
                                : this.minecraft.player.getInventory().getSelectedSlot())))
                .bounds(10, contentTop + 46, Math.min(200, width - 20), 20).build();
        add.accept(selected);
        this.widgets.add(selected);
    }

    private void open(SlotRef target) {
        this.minecraft.gui.setScreen(new ItemWorkshopScreen(target));
    }

    public void applyVisibility(boolean visible) {
        for (AbstractWidget widget : this.widgets) {
            widget.visible = visible;
        }
    }

    public void refresh() {
        // The panel is a launcher; its status line is static and translated.
    }

    public void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int y = this.contentTop + 72;
        for (String line : lines()) {
            graphics.text(this.font, trim(line, this.width - 20), 10, y, UiColors.NEUTRAL);
            y += 11;
        }
    }

    private List<String> lines() {
        List<String> lines = new ArrayList<>();
        lines.add(this.status);
        lines.add(I18n.s("toolkit.item.tab.where"));
        lines.add(I18n.s("toolkit.item.tab.readonly"));
        lines.add(I18n.s("toolkit.item.tab.remote"));
        if (this.minecraft.player != null) {
            lines.add(I18n.s("toolkit.item.tab.selected",
                    this.minecraft.player.getInventory().getSelectedSlot() + 1));
        }
        return lines;
    }

    public String layoutSummary() {
        return "itemTab contentTop=" + this.contentTop + " width=" + this.width
                + " height=" + this.height;
    }

    private String trim(String text, int maxWidth) {
        if (this.font.width(text) <= maxWidth) {
            return text;
        }
        return this.font.plainSubstrByWidth(text, maxWidth - 6) + "...";
    }
}
