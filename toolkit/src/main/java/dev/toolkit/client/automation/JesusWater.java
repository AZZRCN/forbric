package dev.toolkit.client.automation;

import dev.toolkit.client.rules.RulesClient;
import dev.toolkit.core.rules.RuleEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

/**
 * "Walk on water" (the Jesus rule), implemented as a <b>per-player ground plane</b>
 * rather than a block change.
 *
 * <p>Water is not a block-collision feature: {@code BlockBehaviour.getCollisionShape}
 * is already empty for water, and the physics that pull a body down come from
 * {@code FluidState} / {@code Entity.isInWater}. Making the water block solid
 * would be a world edit, would break boats/swimming/respiration, and would apply
 * to every entity. Instead, each client tick, while the rule is enabled:
 *
 * <ul>
 *   <li>find the water surface under the local player;</li>
 *   <li>if the body is below it, place the body on the surface (per-player, local only);</li>
 *   <li>clamp downward velocity to zero (a small upward impulse when descending fast);</li>
 *   <li>reset fall distance.</li>
 * </ul>
 *
 * <p>No block, fluid or item state is written, and no other entity is touched.
 * A remote server owns movement/physics and can correct this, so the rule's
 * badge is LOCK (see {@code RuleCatalog}).
 */
public final class JesusWater {

    private static boolean loggedSurface;
    private static int appliedTicks;

    private JesusWater() {}

    /** Called once per client tick, after the player's own physics step. */
    public static void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            resetLog();
            return;
        }
        RuleEngine engine = RulesClient.engine(mc);
        if (engine.killSwitch() || !engine.enabled("jesus")) {
            resetLog();
            return;
        }
        if (player.isSpectator() || player.isPassenger() || player.getAbilities().flying) {
            return;
        }
        BlockPos feet = player.blockPosition();
        BlockPos waterPos = null;
        FluidState atFeet = mc.level.getFluidState(feet);
        if (isWater(atFeet)) {
            // Find the top of this water column so the body is placed on the real
            // surface in one step instead of climbing one block per tick.
            int top = feet.getY();
            for (int y = feet.getY() + 1; y <= feet.getY() + 5; y++) {
                if (isWater(mc.level.getFluidState(new BlockPos(feet.getX(), y, feet.getZ())))) {
                    top = y;
                } else {
                    break;
                }
            }
            waterPos = new BlockPos(feet.getX(), top, feet.getZ());
        } else {
            BlockPos below = feet.below();
            FluidState belowState = mc.level.getFluidState(below);
            if (isWater(belowState)) {
                waterPos = below;
            }
        }
        if (waterPos == null) {
            return;
        }
        double surface = waterPos.getY() + 1.0;
        Vec3 movement = player.getDeltaMovement();
        boolean belowSurface = player.getY() < surface - 0.001;
        if (belowSurface) {
            player.setPos(player.getX(), surface, player.getZ());
            player.setDeltaMovement(movement.x, 0.0, movement.z);
        } else if (movement.y < -0.4) {
            // Descending fast onto the surface: a small upward impulse, not a teleport.
            player.setDeltaMovement(movement.x, 0.25, movement.z);
        } else if (movement.y < 0.0) {
            player.setDeltaMovement(movement.x, 0.0, movement.z);
        }
        player.fallDistance = 0.0F;
        appliedTicks++;
        if (!loggedSurface) {
            loggedSurface = true;
            System.out.println("[ToolkitAutomation] JESUS ground-plane active waterPos="
                    + waterPos.toShortString() + " surfaceY=" + surface
                    + " playerY=" + player.getY() + " (client-side, local player only)");
        }
    }

    private static boolean isWater(FluidState state) {
        if (state.isEmpty()) {
            return false;
        }
        return state.getType() == Fluids.WATER || state.getType() == Fluids.FLOWING_WATER;
    }

    private static void resetLog() {
        if (loggedSurface) {
            loggedSurface = false;
        }
    }

    /** For the proof: did the ground plane actually apply this run? */
    public static int appliedTicks() {
        return appliedTicks;
    }
}
