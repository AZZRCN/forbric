package dev.toolkit.client.automation;

import com.mojang.blaze3d.platform.InputConstants;
import dev.toolkit.ToolkitMod;
import dev.toolkit.client.rules.RulesClient;
import dev.toolkit.core.automation.MoveIntent;
import dev.toolkit.core.automation.Task;
import dev.toolkit.core.automation.TaskQueue;
import dev.toolkit.core.automation.TaskStatus;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.ClientInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import org.lwjgl.glfw.GLFW;

/**
 * Client wiring for the automation lane: one task queue, the key that opens the
 * automation screen, the physical-input path that turns a {@link MoveIntent}
 * into the same key record a keyboard produces, the always-visible running
 * indicator, and the per-tick hooks for walk-on-water and physics tuning.
 */
@EventBusSubscriber(modid = ToolkitMod.MOD_ID, value = Dist.CLIENT)
public final class AutomationClient {

    private static KeyMapping openKey;
    private static TaskQueue queue;
    private static McTaskWorld world;
    private static volatile MoveIntent intent = MoveIntent.IDLE;
    private static long stoppedNoticeUntil = -1;
    private static java.lang.reflect.Field moveVectorField;

    private AutomationClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        openKey = new KeyMapping("key.toolkit.automation", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F7, KeyMapping.Category.MISC);
        event.register(openKey);
        System.out.println("[ToolkitAutomation] keybind registered: F7 (automation screen)");
    }

    public static McTaskWorld world(Minecraft mc) {
        ensureInit(mc);
        return world;
    }

    public static TaskQueue queue(Minecraft mc) {
        ensureInit(mc);
        return queue;
    }

    private static void ensureInit(Minecraft mc) {
        if (queue != null) {
            return;
        }
        world = new McTaskWorld(mc, AutomationClient::setIntent);
        queue = new TaskQueue(world);
        queue.setShaping(AutomationConfig.get(mc).shaping);
        System.out.println("[ToolkitAutomation] task queue initialised; shaping="
                + queue.shaping() + " config=" + AutomationConfig.path(mc).toAbsolutePath());
    }

    /** Notified by the queue so the HUD can show the last stop briefly. */
    public static void noteStopped() {
        stoppedNoticeUntil = System.nanoTime() + 4_000_000_000L;
    }

    private static void setIntent(MoveIntent next) {
        intent = next == null ? MoveIntent.IDLE : next;
    }

    /**
     * UI entry point: first use goes through the one-sentence confirmation; an
     * accepted start closes the owning screen first so the queue's "no screen
     * open" rail is satisfied rather than bypassed.
     */
    public static Task requestStart(Minecraft mc, Task task, Screen owner) {
        ensureInit(mc);
        AutomationConfig config = AutomationConfig.get(mc);
        if (!config.confirmed) {
            mc.gui.setScreen(new AutomationConsentScreen(mc, () -> {
                mc.gui.setScreen(null);
                submitNow(mc, task);
            }));
            return task;
        }
        if (owner != null) {
            mc.gui.setScreen(null);
        }
        return submitNow(mc, task);
    }

    public static Task submitNow(Minecraft mc, Task task) {
        ensureInit(mc);
        Task submitted = queue.submit(task);
        if (submitted.status() == TaskStatus.REFUSED) {
            System.out.println("[ToolkitAutomation] task refused: " + submitted.message());
        }
        return submitted;
    }

    /** The one switch: the rules kill switch, which also clears the task queue. */
    public static void stopEverything(Minecraft mc) {
        ensureInit(mc);
        queue.cancelAll("UI STOP button");
        RulesClient.engine(mc).setKillSwitch(true);
        noteStopped();
        System.out.println("[ToolkitAutomation] STOP: task queue cleared and rules kill switch on");
    }

    public static void clearKillSwitch(Minecraft mc) {
        RulesClient.engine(mc).setKillSwitch(false);
    }

    public static boolean killSwitch(Minecraft mc) {
        return RulesClient.engine(mc).killSwitch();
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        ensureInit(mc);
        world.poll();
        long previousStop = queue.lastStopTick();
        queue.tick();
        if (queue.lastStopTick() != previousStop) {
            noteStopped();
        }
        if (queue.idle()) {
            world.resetTransient();
            setIntent(MoveIntent.IDLE);
        }
        PhysicsTuning.tick(mc);
        JesusWater.tick(mc);
        if (openKey != null) {
            while (openKey.consumeClick()) {
                mc.gui.setScreen(new AutomationScreen());
                System.out.println("[ToolkitAutomation] opened automation screen");
            }
        }
        AutomationProof.tick(mc, queue, world);
    }

    /**
     * Replaces the key-press record for the local player for one tick. This is
     * the exact field the keyboard writes; no packet is built by this mod.
     */
    @SubscribeEvent
    public static void onMovementInput(MovementInputUpdateEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || event.getEntity() != mc.player) {
            return;
        }
        MoveIntent current = intent;
        if (current == null || !current.forward() && !current.jump() && !current.sneak()) {
            return;
        }
        event.getInput().keyPresses = new Input(current.forward(), false, false, false,
                current.jump(), current.sneak(), false);
        if (current.forward()) {
            // 26.2's KeyboardInput writes the movement vector, not just keyPresses;
            // the NeoForge event fires after that and only exposes keyPresses. A
            // forward key therefore has no effect unless the moveVector field is
            // set to the same (0, 1) keyboard impulse. This is the same field, not
            // a packet: the game's own movement code consumes it.
            setMoveVector(event.getInput());
        }
    }

    private static void setMoveVector(ClientInput input) {
        try {
            if (moveVectorField == null) {
                moveVectorField = ClientInput.class.getDeclaredField("moveVector");
                moveVectorField.setAccessible(true);
            }
            moveVectorField.set(input, new Vec2(0.0F, 1.0F));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            System.out.println("[ToolkitAutomation] movement vector unavailable: " + failure);
        }
    }

    /**
     * Persistent on-screen indicator. Automation is never allowed to be
     * invisible: while a task runs this line is always drawn, and it cannot be
     * disabled (there is no hide setting, by design).
     */
    @SubscribeEvent
    public static void onHud(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        GuiGraphicsExtractor graphics = event.getGuiGraphics();
        int x = 4;
        int y = 16;
        if (queue != null && queue.active() != null) {
            Task active = queue.active();
            graphics.text(mc.font, dev.toolkit.client.I18n.s("toolkit.automation.hud.running",
                    active.name(), active.elapsedTicks(), active.timeoutTicks()), x, y, 0xFFFF8000);
            graphics.text(mc.font, dev.toolkit.client.I18n.s("toolkit.automation.hud.stop"),
                    x, y + 10, 0xFFFFD060);
            return;
        }
        if (queue != null && killSwitch(mc)) {
            graphics.text(mc.font, dev.toolkit.client.I18n.s("toolkit.automation.hud.killed"),
                    x, y, 0xFFFF4040);
            return;
        }
        if (stoppedNoticeUntil > System.nanoTime() && queue != null) {
            java.util.List<Task> history = queue.history();
            String last = history.isEmpty() ? queue.lastStop()
                    : history.get(history.size() - 1).name() + " "
                            + dev.toolkit.client.I18n.s(
                                    history.get(history.size() - 1).status().key());
            graphics.text(mc.font, dev.toolkit.client.I18n.s("toolkit.automation.hud.idle", last),
                    x, y, 0xFFB0B0B0);
        }
    }

    public static MoveIntent intent() {
        return intent;
    }
}
