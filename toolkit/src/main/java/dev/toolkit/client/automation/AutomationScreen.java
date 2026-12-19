package dev.toolkit.client.automation;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Standalone automation screen (F7). The same {@link AutomationTab} can be
 * embedded as the Automation tab of the toolkit editor; this screen exists so
 * the feature is reachable even if the editor's tab wiring is owned by another
 * lane.
 */
public final class AutomationScreen extends Screen {

    private AutomationTab tab;

    public AutomationScreen() {
        super(dev.toolkit.client.I18n.c("toolkit.automation.screen.title"));
    }

    @Override
    protected void init() {
        this.tab = new AutomationTab(this, this.minecraft);
        this.tab.init(this::addRenderableWidget, this.width, this.height);
        this.tab.refresh();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xE8101010);
        graphics.text(this.font, dev.toolkit.client.I18n.s("toolkit.automation.screen.header"),
                10, 6, 0xFF808080);
        this.tab.render(graphics, mouseX, mouseY, partialTick);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(null);
    }
}
