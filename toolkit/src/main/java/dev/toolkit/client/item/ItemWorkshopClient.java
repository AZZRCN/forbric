package dev.toolkit.client.item;

import dev.toolkit.client.I18n;
import dev.toolkit.core.ReflectAccess;
import dev.toolkit.core.item.SlotRef;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.Slot;
import net.neoforged.neoforge.client.event.ScreenEvent;

import java.lang.reflect.Field;

/**
 * The inventory-screen entry point: a visible <b>Item workshop</b> button on
 * every container screen, plus the last-hovered-slot tracking that makes "the
 * stack under the cursor" mean what it says.
 *
 * <p>The button is deliberately added through {@code ScreenEvent.Init.Post}
 * rather than a key binding, so it is discoverable without documentation. The
 * hovered slot is read from the screen's own protected {@code hoveredSlot}
 * field with the toolkit's reflection layer; moving the mouse onto the button
 * keeps the previously hovered slot, and with no slot hovered the workshop falls
 * back to the selected hotbar stack.
 */
public final class ItemWorkshopClient {

    private static Slot lastHovered;
    private static Field hoveredField;
    private static boolean fieldResolved;

    private ItemWorkshopClient() {}

    public static void register() {
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                (ScreenEvent.Init.Post event) -> onInit(event));
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                (ScreenEvent.Render.Post event) -> trackHover(event.getScreen()));
    }

    private static void onInit(ScreenEvent.Init.Post event) {
        Screen screen = event.getScreen();
        if (!(screen instanceof AbstractContainerScreen<?> container)) {
            return;
        }
        // A new screen starts with no known hover; a slot from the previous
        // inventory must never leak into this one.
        lastHovered = null;
        int width = Math.min(120, screen.width - 10);
        Button button = Button.builder(I18n.c("toolkit.item.button.inventory"),
                        pressed -> openFor(screen, container))
                .bounds(4, 4, width, 18).build();
        event.addListener(button);
    }

    private static void trackHover(Screen screen) {
        if (!(screen instanceof AbstractContainerScreen<?>)) {
            return;
        }
        if (!fieldResolved) {
            hoveredField = ReflectAccess.findField(screen.getClass(), "hoveredSlot");
            fieldResolved = true;
        }
        if (hoveredField == null) {
            return;
        }
        try {
            Object value = ReflectAccess.read(screen, hoveredField);
            if (value instanceof Slot slot) {
                lastHovered = slot;
            }
        } catch (Throwable ignored) {
            // A screen that refuses reflection simply falls back to the hotbar.
        }
    }

    private static void openFor(Screen screen, AbstractContainerScreen<?> container) {
        Minecraft mc = Minecraft.getInstance();
        SlotRef target = null;
        Slot hovered = lastHovered;
        if (hovered != null && hovered.index >= 0
                && hovered.index < container.getMenu().slots.size()) {
            target = SlotRef.menu(hovered.index);
        } else if (mc.player != null) {
            target = SlotRef.hotbar(mc.player.getInventory().getSelectedSlot());
        }
        if (target == null) {
            return;
        }
        System.out.println("[ToolkitItem] open workshop source=inventory target=" + target.key()
                + " hovered=" + (hovered == null ? "none" : hovered.index));
        mc.gui.setScreen(ItemWorkshopScreen.fromInventory(target, screen));
    }

    /** Evidence hook: the last slot the workshop would use from an inventory screen. */
    public static String lastHoveredKey() {
        return lastHovered == null ? "none" : "menu:" + lastHovered.index;
    }
}
