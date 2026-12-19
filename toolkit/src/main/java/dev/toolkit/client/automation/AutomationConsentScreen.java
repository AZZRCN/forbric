package dev.toolkit.client.automation;

import dev.toolkit.client.I18n;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * The mandatory first-use confirmation. One sentence states the product
 * position; it is shown before the very first task and the acceptance is
 * persisted in {@code toolkit/automation.json}.
 *
 * <p>The consent sentence is a translation key with the same strength as the
 * English one: turning only the player's own input into movement in their own
 * world, no remote effect (LOCK), and nothing hides activity from the server
 * operator.
 */
public final class AutomationConsentScreen extends Screen {

    private final Minecraft minecraft;
    private final Runnable onAccept;

    public AutomationConsentScreen(Minecraft minecraft, Runnable onAccept) {
        super(I18n.c("toolkit.automation.consent.title"));
        this.minecraft = minecraft;
        this.onAccept = onAccept;
    }

    @Override
    protected void init() {
        int center = this.width / 2;
        this.addRenderableWidget(Button.builder(I18n.c("toolkit.automation.consent.accept"),
                button -> {
                    AutomationConfig config = AutomationConfig.get(this.minecraft);
                    config.confirmed = true;
                    config.save(this.minecraft);
                    System.out.println("[ToolkitAutomation] first-use confirmation accepted");
                    this.onAccept.run();
                }).bounds(center - 130, this.height - 48, 124, 20).build());
        this.addRenderableWidget(Button.builder(I18n.c("toolkit.automation.consent.cancel"),
                button -> {
                    System.out.println("[ToolkitAutomation] first-use confirmation cancelled");
                    this.minecraft.gui.setScreen(null);
                }).bounds(center + 6, this.height - 48, 124, 20).build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xF0181010);
        graphics.text(this.font, I18n.s("toolkit.automation.consent.header"), 20, 24, 0xFFFF5555);
        List<String> lines = wrap(I18n.s("toolkit.automation.consent.sentence"),
                Math.max(30, this.width - 40));
        int y = 48;
        for (String line : lines) {
            graphics.text(this.font, line, 20, y, 0xFFF0F0F0);
            y += 11;
        }
        graphics.text(this.font, I18n.s("toolkit.automation.consent.saved",
                        AutomationConfig.path(this.minecraft)),
                20, y + 8, 0xFF909090);
        graphics.text(this.font, I18n.s("toolkit.automation.consent.indicator"),
                20, y + 19, 0xFF909090);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    /**
     * Wraps a sentence to the screen width. Chinese has no spaces, so the wrap is
     * done per character (measured, not counted); English still breaks at spaces.
     */
    private List<String> wrap(String text, int maxChars) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            boolean wide = ch >= 0x2E80;
            int limit = wide ? Math.max(12, maxChars * 2 / 3) : maxChars;
            if (line.length() > 0 && line.length() + 1 > limit && ch != ' ') {
                lines.add(line.toString());
                line.setLength(0);
            }
            line.append(ch);
        }
        if (line.length() > 0) {
            lines.add(line.toString());
        }
        return lines;
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(null);
    }
}
