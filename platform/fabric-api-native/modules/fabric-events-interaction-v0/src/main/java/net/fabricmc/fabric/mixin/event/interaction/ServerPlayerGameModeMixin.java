package net.fabricmc.fabric.mixin.event.interaction;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;

/**
 * Fires {@link PlayerBlockBreakEvents#AFTER} from the place the block is actually destroyed.
 *
 * <h2>Why this is the module's first mixin (2026-10-24)</h2>
 * The module used to declare "no mixin config, so mixin selection cannot fail", and refused this event. The
 * manifest reasoned it out correctly: upstream injects at the {@code Block.destroy} call inside
 * {@code ServerPlayerGameMode.destroyBlock}, and "NeoForge's patch moved that call into a new private
 * {@code removeBlock} method (measured: present 1x in vanilla inside the slice, 0x in NeoForge-patched
 * Minecraft)".
 *
 * <p>That measurement is right and the conclusion drawn from it was wrong. {@code javap} on the deployed jar:
 *
 * <pre>{@code
 * private boolean removeBlock(BlockPos, BlockState, boolean, ItemStack);   // line 41: Block.destroy
 * }</pre>
 *
 * so the anchor is not gone, it is one method down. The two {@code state} values also line up: every call site
 * in {@code destroyBlock} passes slot 6 ({@code adjustedState}) as this method's {@code state} parameter, which
 * is exactly the local upstream captures.
 *
 * <h2>The one divergence, stated up front</h2>
 * Upstream hands the listener the {@code blockEntity} local it captured earlier in {@code destroyBlock}.
 * {@code removeBlock} has no such local, so this implementation asks the level for the block entity at the
 * same moment ({@link ServerLevel#getBlockEntity(BlockPos)}). For a block that has one, that is the same
 * instance - but it is a lookup, not a captured reference, and the drive measures it rather than assuming it.
 */
@Mixin(ServerPlayerGameMode.class)
public class ServerPlayerGameModeMixin {
    @Shadow
    @Final
    protected ServerPlayer player;

    @Shadow
    protected ServerLevel level;

    /**
     * The block entity as it was <b>before</b> the break, captured on the way in.
     *
     * <p>Why this exists, measured 2026-10-24 by the acceptance drive rather than reasoned: the first version
     * looked the entity up at the injection point and the chest case came back <b>null</b>. The bytecode says
     * why - {@code removeBlock} calls {@code state.onDestroyedByPlayer(...)} at offset 21, which replaces the
     * block and drops its block entity, and only then calls {@code Block.destroy} at 41, where this injector
     * fires. Upstream never has that problem because it captures the {@code blockEntity} local of
     * {@code destroyBlock}, i.e. before the destruction.
     *
     * <p>The capture therefore happens at {@code destroyBlock} HEAD - the same place NeoForge posts
     * {@code BreakBlockEvent}, where the drive observes the entity still present - and is consumed by the
     * AFTER dispatch. A thread-local, not a map: both calls are on the same thread, and a break cancelled
     * before reaching {@code removeBlock} needs no cleanup.
     */
    @Unique
    private static final ThreadLocal<BlockEntity> fabric_PRE_BREAK_ENTITY = new ThreadLocal<>();

    @Inject(method = "destroyBlock", at = @At("HEAD"))
    private void forbric$capturePreBreakEntity(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        fabric_PRE_BREAK_ENTITY.set(this.level.getBlockEntity(pos));
    }

    @Inject(method = "removeBlock",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/Block;destroy(Lnet/minecraft/world/level/LevelAccessor;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)V"))
    private void forbric$afterBlockBreak(BlockPos pos, BlockState state, boolean canHarvest, ItemStack toolStack,
            CallbackInfoReturnable<Boolean> cir) {
        BlockEntity captured = fabric_PRE_BREAK_ENTITY.get();
        fabric_PRE_BREAK_ENTITY.remove();

        // A lookup only as the fallback for a caller that did not come through destroyBlock: no capture means
        // no pre-break entity, and null is honest where an invented instance would not be.
        BlockEntity blockEntity = captured != null ? captured : this.level.getBlockEntity(pos);

        PlayerBlockBreakEvents.AFTER.invoker().afterBlockBreak(this.level, this.player, pos, state, blockEntity);
    }
}
