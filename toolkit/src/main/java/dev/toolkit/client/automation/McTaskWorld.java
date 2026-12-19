package dev.toolkit.client.automation;

import dev.toolkit.core.automation.BlockCoord;
import dev.toolkit.core.automation.BlockFilter;
import dev.toolkit.core.automation.BreakResult;
import dev.toolkit.core.automation.MoveIntent;
import dev.toolkit.core.automation.TaskWorld;
import dev.toolkit.core.automation.Vec3;
import dev.toolkit.core.rules.RuleEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Set;
import java.util.function.Consumer;

/**
 * The live-game implementation of {@link TaskWorld}. Everything a task asks for
 * becomes either a read, a normal interaction through {@code MultiPlayerGameMode},
 * or a key-press record; no world writes and no hand-built packets.
 */
public final class McTaskWorld implements TaskWorld {

    /**
     * Blocks the pathfinder treats as impassable. Lava is also caught through the
     * fluid tag; the rest are the contact/environment hazards a walking player
     * must not enter. Magma is included because it damages while stood on.
     */
    private static final Set<String> DAMAGING_BLOCKS = Set.of(
            "minecraft:lava",
            "minecraft:fire",
            "minecraft:soul_fire",
            "minecraft:cactus",
            "minecraft:magma_block",
            "minecraft:campfire",
            "minecraft:soul_campfire",
            "minecraft:powder_snow",
            "minecraft:sweet_berry_bush",
            "minecraft:wither_rose");

    private final Minecraft minecraft;
    private final Consumer<MoveIntent> moveSink;
    private long clock;
    private float lastHealth = Float.NaN;
    private boolean damagePending;
    private int breaksAttempted;

    public McTaskWorld(Minecraft minecraft, Consumer<MoveIntent> moveSink) {
        this.minecraft = minecraft;
        this.moveSink = moveSink;
    }

    /** Advances the client clock and latches a health drop for the queue. */
    public void poll() {
        this.clock++;
        LocalPlayer player = this.minecraft.player;
        if (player == null) {
            this.lastHealth = Float.NaN;
            return;
        }
        float health = player.getHealth();
        if (!Float.isNaN(this.lastHealth) && health < this.lastHealth - 1.0E-4F) {
            this.damagePending = true;
        }
        this.lastHealth = health;
    }

    /** Drains a damage latch that happened while the queue was idle. */
    public void resetTransient() {
        this.damagePending = false;
    }

    public int breaksAttempted() {
        return this.breaksAttempted;
    }

    /** Used by the proof to show the effective movement attributes of both sides. */
    public float health() {
        return this.minecraft.player == null ? -1.0F : this.minecraft.player.getHealth();
    }

    @Override
    public long tick() {
        return this.clock;
    }

    @Override
    public Vec3 position() {
        LocalPlayer player = this.minecraft.player;
        return player == null ? Vec3.ZERO : new Vec3(player.getX(), player.getY(), player.getZ());
    }

    @Override
    public boolean onGround() {
        return this.minecraft.player != null && this.minecraft.player.onGround();
    }

    @Override
    public boolean screenOpen() {
        return this.minecraft.gui.screen() != null;
    }

    @Override
    public boolean dead() {
        LocalPlayer player = this.minecraft.player;
        return player == null || player.isDeadOrDying() || player.getHealth() <= 0.0F;
    }

    @Override
    public boolean killSwitch() {
        RuleEngine engine = dev.toolkit.client.rules.RulesClient.engine(this.minecraft);
        return engine.killSwitch();
    }

    @Override
    public boolean damagedSinceLastPoll() {
        boolean value = this.damagePending;
        this.damagePending = false;
        return value;
    }

    @Override
    public boolean playerInputActive() {
        if (this.minecraft.options == null) {
            return false;
        }
        return this.minecraft.options.keyUp.isDown()
                || this.minecraft.options.keyDown.isDown()
                || this.minecraft.options.keyLeft.isDown()
                || this.minecraft.options.keyRight.isDown()
                || this.minecraft.options.keyJump.isDown()
                || this.minecraft.options.keyShift.isDown()
                || this.minecraft.options.keySprint.isDown()
                || this.minecraft.options.keyAttack.isDown()
                || this.minecraft.mouseHandler.isLeftPressed();
    }

    @Override
    public String dimension() {
        LocalPlayer player = this.minecraft.player;
        if (player == null || player.level() == null) {
            return "none";
        }
        return player.level().dimension().identifier().toString();
    }

    @Override
    public boolean isAir(BlockCoord pos) {
        return this.minecraft.level != null && this.minecraft.level.getBlockState(pos(pos)).isAir();
    }

    @Override
    public boolean isSolid(BlockCoord pos) {
        if (this.minecraft.level == null) {
            return false;
        }
        BlockState state = this.minecraft.level.getBlockState(pos(pos));
        return !state.getCollisionShape(this.minecraft.level, pos(pos)).isEmpty();
    }

    @Override
    public String blockId(BlockCoord pos) {
        if (this.minecraft.level == null) {
            return "";
        }
        BlockState state = this.minecraft.level.getBlockState(pos(pos));
        if (state.isAir()) {
            return "minecraft:air";
        }
        return String.valueOf(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    @Override
    public boolean isDamaging(BlockCoord pos) {
        if (this.minecraft.level == null) {
            return false;
        }
        BlockPos blockPos = pos(pos);
        BlockState state = this.minecraft.level.getBlockState(blockPos);
        if (DAMAGING_BLOCKS.contains(String.valueOf(
                BuiltInRegistries.BLOCK.getKey(state.getBlock())))) {
            return true;
        }
        // Covers flowing lava as well as the source block, and any modded fluid
        // that carries the lava tag.
        return this.minecraft.level.getFluidState(blockPos).is(FluidTags.LAVA);
    }

    @Override
    public boolean isWater(BlockCoord pos) {
        return this.minecraft.level != null
                && this.minecraft.level.getFluidState(pos(pos)).is(FluidTags.WATER);
    }

    @Override
    public boolean isLoaded(BlockCoord pos) {
        return this.minecraft.level != null && this.minecraft.level.isLoaded(pos(pos));
    }

    @Override
    public BlockCoord nearestMatch(BlockCoord center, int radius, BlockFilter filter, Set<BlockCoord> excluded) {
        if (this.minecraft.level == null) {
            return null;
        }
        int x0 = center.x() - radius;
        int y0 = Math.max(this.minecraft.level.getMinY(), center.y() - radius);
        int z0 = center.z() - radius;
        int x1 = center.x() + radius;
        int y1 = Math.min(this.minecraft.level.getMaxY(), center.y() + radius);
        int z1 = center.z() + radius;
        BlockCoord best = null;
        double bestDistance = Double.MAX_VALUE;
        Vec3 centerPoint = center.center();
        for (BlockPos cursor : BlockPos.betweenClosed(x0, y0, z0, x1, y1, z1)) {
            if (!this.minecraft.level.isLoaded(cursor)) {
                continue;
            }
            BlockState state = this.minecraft.level.getBlockState(cursor);
            if (state.isAir()) {
                continue;
            }
            String id = String.valueOf(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
            if (!filter.matches(id)) {
                continue;
            }
            BlockCoord candidate = new BlockCoord(cursor.getX(), cursor.getY(), cursor.getZ());
            if (excluded != null && excluded.contains(candidate)) {
                continue;
            }
            double distance = candidate.center().distanceTo(centerPoint);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        return best;
    }

    @Override
    public double reach() {
        LocalPlayer player = this.minecraft.player;
        return player == null ? 0.0 : player.blockInteractionRange();
    }

    @Override
    public void lookAt(Vec3 target) {
        LocalPlayer player = this.minecraft.player;
        if (player == null) {
            return;
        }
        Vec3 eye = new Vec3(player.getX(), player.getEyeY(), player.getZ());
        float yaw = dev.toolkit.core.automation.LiteWalk.yawTo(eye, target);
        float pitch = dev.toolkit.core.automation.LiteWalk.pitchTo(eye, target);
        player.setYRot(yaw);
        player.setYHeadRot(yaw);
        player.setXRot(pitch);
    }

    @Override
    public void selectBestTool(BlockCoord pos) {
        LocalPlayer player = this.minecraft.player;
        if (player == null || this.minecraft.level == null) {
            return;
        }
        BlockState state = this.minecraft.level.getBlockState(pos(pos));
        int bestSlot = -1;
        float bestSpeed = -1.0F;
        boolean bestCorrect = false;
        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            boolean correct = stack.isCorrectToolForDrops(state);
            float speed = stack.getDestroySpeed(state);
            if (correct && !bestCorrect || correct == bestCorrect && speed > bestSpeed) {
                bestCorrect = correct;
                bestSpeed = speed;
                bestSlot = slot;
            }
        }
        if (bestSlot >= 0) {
            player.getInventory().setSelectedSlot(bestSlot);
        }
    }

    @Override
    public BreakResult breakBlock(BlockCoord pos, boolean start) {
        if (this.minecraft.gameMode == null || this.minecraft.level == null) {
            return BreakResult.FAILED;
        }
        BlockPos blockPos = pos(pos);
        this.breaksAttempted++;
        boolean destroyed;
        if (start) {
            destroyed = this.minecraft.gameMode.startDestroyBlock(blockPos, Direction.UP);
            if (this.minecraft.player != null) {
                System.out.println("[ToolkitAutomation] BREAK start " + pos.brief()
                        + " clientDist=" + String.format(java.util.Locale.ROOT, "%.2f",
                                pos.distanceTo(new Vec3(this.minecraft.player.getX(),
                                        this.minecraft.player.getY(), this.minecraft.player.getZ())))
                        + " mode=" + this.minecraft.gameMode.getPlayerMode()
                        + " instabuild=" + this.minecraft.player.getAbilities().instabuild
                        + " result=" + destroyed);
            }
        } else {
            destroyed = this.minecraft.gameMode.continueDestroyBlock(blockPos, Direction.UP);
        }
        if (this.minecraft.level.getBlockState(blockPos).isAir()) {
            return BreakResult.COMPLETE;
        }
        // NOTE: startDestroyBlock/continueDestroyBlock return true for "the action
        // was accepted/started", not only for "the block is gone" (the survival
        // path returns true on the first START and on every progress tick). The
        // only honest completion signal is the block state itself.
        return BreakResult.IN_PROGRESS;
    }

    @Override
    public void stopBreaking() {
        if (this.minecraft.gameMode != null) {
            this.minecraft.gameMode.stopDestroyBlock();
        }
    }

    @Override
    public void applyMove(MoveIntent intent) {
        MoveIntent next = intent == null ? MoveIntent.IDLE : intent;
        LocalPlayer player = this.minecraft.player;
        // The generated movement is relative to the player's facing; turning the
        // body is the same client-side look action a mouse produces.
        if (player != null && (next.forward() || next.jump())) {
            player.setYRot(next.yaw());
            player.setYHeadRot(next.yaw());
        }
        this.moveSink.accept(next);
    }

    @Override
    public void stopMove() {
        this.moveSink.accept(MoveIntent.IDLE);
    }

    @Override
    public int countItem(String itemId) {
        LocalPlayer player = this.minecraft.player;
        if (player == null) {
            return 0;
        }
        String target = BlockFilter.normalize(itemId);
        int count = 0;
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }
            String id = String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()));
            if (target.equals(BlockFilter.normalize(id))) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static BlockPos pos(BlockCoord pos) {
        return new BlockPos(pos.x(), pos.y(), pos.z());
    }
}
