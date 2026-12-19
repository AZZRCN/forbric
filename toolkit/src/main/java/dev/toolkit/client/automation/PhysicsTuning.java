package dev.toolkit.client.automation;

import dev.toolkit.client.rules.RulesClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.UUID;

/**
 * The physics-tuning panel engine. Values are real attribute modifiers on the
 * client player and on the integrated-server player, so in singleplayer the
 * effect is the game's own physics, not a displayed number.
 *
 * <p>On a remote server only the client half can be applied; the server owns the
 * player's attributes. The panel says this next to its values.
 *
 * <p>No world blocks are touched. Max fall speed is a per-tick clamp on the
 * local player's downward velocity, because vanilla has no fall-speed attribute.
 */
public final class PhysicsTuning {

    public static final String ID_GRAVITY = "toolkit:automation_gravity";
    public static final String ID_FRICTION = "toolkit:automation_friction";
    public static final String ID_AIR_DRAG = "toolkit:automation_air_drag";
    public static final String ID_STEP_HEIGHT = "toolkit:automation_step_height";
    public static final String ID_JUMP = "toolkit:automation_jump";

    private static final List<String> IDS = List.of(ID_GRAVITY, ID_FRICTION, ID_AIR_DRAG,
            ID_STEP_HEIGHT, ID_JUMP);

    private static String lastSignature = "";
    private static int ticks;

    private PhysicsTuning() {}

    /** Called once per client tick by {@link AutomationClient}. */
    public static void tick(Minecraft mc) {
        AutomationConfig config = AutomationConfig.get(mc);
        boolean killed = RulesClient.engine(mc).killSwitch();
        if (killed) {
            if (!lastSignature.equals("killed")) {
                remove(mc);
                lastSignature = "killed";
                info("physics cleared by kill switch");
            }
            return;
        }
        String signature = config.gravityPercent + "/" + config.frictionPercent + "/"
                + config.airDragPercent + "/" + config.stepHeightAdd + "/"
                + config.jumpStrengthAdd;
        boolean changed = !signature.equals(lastSignature);
        if (changed || ++ticks % 20 == 0) {
            apply(mc, config);
            lastSignature = signature;
        }
        clampFall(mc, config);
    }

    /** Applies the current values immediately (UI Apply button). */
    public static void applyNow(Minecraft mc) {
        AutomationConfig config = AutomationConfig.get(mc);
        apply(mc, config);
        lastSignature = config.gravityPercent + "/" + config.frictionPercent + "/"
                + config.airDragPercent + "/" + config.stepHeightAdd + "/"
                + config.jumpStrengthAdd;
        info("physics applied gravity=" + pct(config.gravityPercent)
                + " friction=" + pct(config.frictionPercent)
                + " airDrag=" + pct(config.airDragPercent)
                + " step+" + config.stepHeightAdd
                + " jump+" + config.jumpStrengthAdd
                + " maxFall=" + config.maxFallSpeed);
    }

    public static void reset(Minecraft mc) {
        AutomationConfig config = AutomationConfig.get(mc);
        config.resetPhysics();
        config.save(mc);
        remove(mc);
        lastSignature = "";
        info("physics reset to vanilla values");
    }

    private static void apply(Minecraft mc, AutomationConfig config) {
        LocalPlayer client = mc.player;
        if (client != null) {
            applyTo(client, config);
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null && client != null) {
            UUID id = client.getUUID();
            server.execute(() -> {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.getUUID().equals(id)) {
                        applyTo(player, config);
                    }
                }
            });
        }
    }

    private static void remove(Minecraft mc) {
        LocalPlayer client = mc.player;
        if (client != null) {
            removeFrom(client);
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null && client != null) {
            UUID id = client.getUUID();
            server.execute(() -> {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (player.getUUID().equals(id)) {
                        removeFrom(player);
                    }
                }
            });
        }
    }

    private static void applyTo(Player player, AutomationConfig config) {
        set(player, Attributes.GRAVITY, ID_GRAVITY, config.gravityPercent / 100.0,
                AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL);
        set(player, Attributes.FRICTION_MODIFIER, ID_FRICTION, config.frictionPercent / 100.0,
                AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL);
        set(player, Attributes.AIR_DRAG_MODIFIER, ID_AIR_DRAG, config.airDragPercent / 100.0,
                AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL);
        set(player, Attributes.STEP_HEIGHT, ID_STEP_HEIGHT, config.stepHeightAdd,
                AttributeModifier.Operation.ADD_VALUE);
        set(player, Attributes.JUMP_STRENGTH, ID_JUMP, config.jumpStrengthAdd,
                AttributeModifier.Operation.ADD_VALUE);
    }

    private static void set(Player player, Holder<Attribute> attribute, String id, double amount,
            AttributeModifier.Operation operation) {
        AttributeInstance instance = player.getAttribute(attribute);
        if (instance == null) {
            return;
        }
        Identifier identifier = Identifier.parse(id);
        if (Math.abs(amount) < 1.0E-9) {
            instance.removeModifier(identifier);
            return;
        }
        instance.addOrUpdateTransientModifier(new AttributeModifier(identifier, amount, operation));
    }

    private static void removeFrom(Player player) {
        for (String id : IDS) {
            applyRemoval(player, id);
        }
    }

    private static void applyRemoval(Player player, String id) {
        Identifier identifier = Identifier.parse(id);
        for (Holder<Attribute> attribute : List.of(Attributes.GRAVITY, Attributes.FRICTION_MODIFIER,
                Attributes.AIR_DRAG_MODIFIER, Attributes.STEP_HEIGHT, Attributes.JUMP_STRENGTH)) {
            AttributeInstance instance = player.getAttribute(attribute);
            if (instance != null) {
                instance.removeModifier(identifier);
            }
        }
    }

    private static void clampFall(Minecraft mc, AutomationConfig config) {
        LocalPlayer player = mc.player;
        if (player == null || config.maxFallSpeed <= 0 || config.maxFallSpeed >= 3.919) {
            return;
        }
        Vec3 movement = player.getDeltaMovement();
        if (movement.y < -config.maxFallSpeed) {
            player.setDeltaMovement(movement.x, -config.maxFallSpeed, movement.z);
        }
    }

    /** Effective value of the gravity attribute, for the UI and the proof. */
    public static double effective(Minecraft mc, Holder<Attribute> attribute) {
        LocalPlayer player = mc.player;
        if (player == null || player.getAttribute(attribute) == null) {
            return Double.NaN;
        }
        return player.getAttribute(attribute).getValue();
    }

    public static double effectiveServer(Minecraft mc, Holder<Attribute> attribute) {
        IntegratedServer server = mc.getSingleplayerServer();
        LocalPlayer client = mc.player;
        if (server == null || client == null) {
            return Double.NaN;
        }
        // Server reads are cheap enough for the proof and the UI; callers run
        // them from the client thread only for display.
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.getUUID().equals(client.getUUID()) && player.getAttribute(attribute) != null) {
                return player.getAttribute(attribute).getValue();
            }
        }
        return Double.NaN;
    }

    public static String pct(double percent) {
        return String.format(java.util.Locale.ROOT, "%+.0f%%", percent);
    }

    private static void info(String message) {
        System.out.println("[ToolkitAutomation] " + message);
    }
}
