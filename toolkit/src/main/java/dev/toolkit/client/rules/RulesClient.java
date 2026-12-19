package dev.toolkit.client.rules;

import dev.toolkit.ToolkitMod;
import dev.toolkit.client.RowListWidget;
import dev.toolkit.core.rules.Rule;
import dev.toolkit.core.rules.RuleBehavior;
import dev.toolkit.core.rules.RuleCatalog;
import dev.toolkit.core.rules.RuleEngine;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.entity.player.Input;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.event.entity.living.LivingFallEvent;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Client wiring for the rules engine.
 *
 * <p>Registered with {@link EventBusSubscriber} on this class instead of editing
 * the pre-existing ToolkitClient/ToolkitScreen wiring: that keeps this lane in
 * new files while still using NeoForge's own game bus. The screen is opened by
 * {@code F9} (polled here rather than registered as a KeyMapping because mod-bus
 * registration would need an edit to shared wiring; documented as a limitation).
 */
@EventBusSubscriber(modid = ToolkitMod.MOD_ID, value = Dist.CLIENT)
public final class RulesClient {

    private static RuleEngine engine;
    private static McRuleEnvironment environment;
    private static boolean loaded;
    private static int ticks;
    private static UUID lastPlayerId;
    private static KeyMapping openKey;

    /** Set by the proof driver so it can drive the jump key without real input. */
    private static volatile boolean proofJump;

    /**
     * LivingFallEvent diagnostics, read by {@code GapsProof} only. They record
     * every fall event the handler sees (rule on or off) and the concrete entity
     * class, which is how the no-fall-damage report can say whether the
     * integrated-server {@code ServerPlayer} damage path was reached or only a
     * client-side event fired.
     */
    public static final java.util.Set<String> fallEntityClasses =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    public static volatile int fallEvents;
    public static volatile int fallCancelled;
    public static volatile double lastFallDistance = -1.0;

    public static void resetFallDiagnostics() {
        fallEntityClasses.clear();
        fallEvents = 0;
        fallCancelled = 0;
        lastFallDistance = -1.0;
    }

    private RulesClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        openKey = new KeyMapping("key.toolkit.rules", com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F9, KeyMapping.Category.MISC);
        event.register(openKey);
        System.out.println("[ToolkitRules] keybind registered: F9");
    }

    public static RuleEngine engine(Minecraft mc) {
        ensureInit(mc);
        return engine;
    }

    private static void ensureInit(Minecraft mc) {
        if (engine != null) {
            return;
        }
        environment = new McRuleEnvironment(mc);
        List<Rule> rules = RuleCatalog.defaults();
        for (Rule rule : rules) {
            RuleBehavior attachment = switch (rule.id()) {
                case "flight" -> RuleBehaviors.flight();
                case "noclip" -> RuleBehaviors.noclip();
                case "fast-place" -> RuleBehaviors.fastPlace();
                case "auto-tool" -> RuleBehaviors.autoTool();
                case "freecam" -> RuleBehaviors.freecam();
                case "x-ray" -> RuleBehaviors.xray();
                default -> null;
            };
            if (attachment != null) {
                rule.withBehavior(attachment);
            }
        }
        Path configPath = mc.gameDirectory.toPath().resolve("toolkit").resolve("rules.json");
        engine = new RuleEngine(rules, environment, configPath);
        engine.load();
        loaded = true;
        System.out.println("[ToolkitRules] init config=" + configPath.toAbsolutePath()
                + " rules=" + rules.size());
    }

    public static boolean isLoaded() {
        return loaded;
    }

    /** Called by the proof driver (and the screen) to toggle without a key. */
    public static void setEnabled(Minecraft mc, String id, boolean enabled) {
        engine(mc).setEnabled(id, enabled);
    }

    public static void setProofJump(boolean held) {
        proofJump = held;
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        ensureInit(mc);
        GapsProof.preTick(mc);
        engine.tick();

        if (mc.player != null) {
            if (lastPlayerId == null || !lastPlayerId.equals(mc.player.getUUID())) {
                lastPlayerId = mc.player.getUUID();
                // A new player instance (world join/respawn) has fresh attributes.
                engine.reapplyAll();
            }
        } else {
            lastPlayerId = null;
        }
        // Cheap self-healing: modifiers can be lost by a game-mode change or a
        // dimension transfer; re-applying the enabled set is idempotent.
        if (++ticks % 20 == 0 && mc.player != null) {
            engine.reapplyAll();
        }

        if (openKey != null) {
            while (openKey.consumeClick()) {
                mc.gui.setScreen(new RulesScreen(engine));
                System.out.println("[ToolkitRules] opened rules screen");
            }
        }

        RulesProof.tick(mc, engine);
        GapsProof.tick(mc, engine);
    }

    /**
     * Drives the jump input for the flight/high-jump proofs. This is the same
     * input path a player's space bar uses (the game reads
     * {@code input.keyPresses.jump}); it is not a movement teleport.
     */
    @SubscribeEvent
    public static void onMovementInput(MovementInputUpdateEvent event) {
        if (!proofJump) {
            return;
        }
        event.getInput().keyPresses = new Input(false, false, false, false, true, false, false);
    }

    /** No-fall-damage: cancel the fall for the local player only. */
    @SubscribeEvent
    public static void onFall(LivingFallEvent event) {
        Minecraft mc = Minecraft.getInstance();
        fallEvents++;
        fallEntityClasses.add(event.getEntity().getClass().getName());
        lastFallDistance = event.getDistance();
        if (engine == null || !engine.enabled("no-fall-damage") || mc.player == null) {
            return;
        }
        if (event.getEntity().getUUID().equals(mc.player.getUUID())) {
            event.setCanceled(true);
            event.setDistance(0.0);
            fallCancelled++;
        }
    }

    /**
     * Persistent HUD indicator: a cheat the player forgot cannot be invisible.
     * Drawn after the vanilla HUD so it is not covered by it.
     */
    @SubscribeEvent
    public static void onHud(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (engine == null || mc.player == null || mc.level == null) {
            return;
        }
        GuiGraphicsExtractor graphics = event.getGuiGraphics();
        int x = 4;
        int y = 4;
        if (engine.killSwitch()) {
            graphics.text(mc.font, dev.toolkit.client.I18n.s("toolkit.rules.hud.killed"), x, y,
                    dev.toolkit.client.UiColors.NO_DATA);
            return;
        }
        int active = engine.activeCount();
        if (active > 0) {
            String text = dev.toolkit.client.I18n.s("toolkit.rules.hud.active", active);
            graphics.text(mc.font, text, x, y, dev.toolkit.client.UiColors.WARN);
        }
    }

    /** Used by the screen to show a compact list row. */
    public static String rowLabel(Rule rule) {
        String state = dev.toolkit.client.I18n.s(rule.enabled()
                ? "toolkit.rules.state.on" : "toolkit.rules.state.off");
        String title = dev.toolkit.client.I18n.s("toolkit.rule." + rule.id() + ".title");
        return dev.toolkit.client.I18n.s("toolkit.rules.row", rule.badge().compact(), state,
                title, dev.toolkit.client.I18n.s(rule.reach().key()));
    }

    static RowListWidget.Row row(Rule rule) {
        return new RowListWidget.Row(rowLabel(rule), rule, 0, false);
    }
}
