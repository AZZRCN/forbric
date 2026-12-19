package net.fabricmc.fabric.mixin.event.interaction;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.player.PlayerPickItemEvents;

/**
 * Fires {@link PlayerPickItemEvents#BLOCK} and {@link PlayerPickItemEvents#ENTITY} for the middle-click pick
 * packet.
 *
 * <h2>The descriptor is a measurement, not a copy</h2>
 * The call inside {@code handlePickItemFromBlock} is the FOUR-argument overload
 *
 * <pre>BlockState.getCloneItemStack(BlockPos, LevelReader, boolean, Player)</pre>
 *
 * where vanilla - and therefore upstream's injector - calls the three-argument one. The player-sensitive
 * overload is a NeoForge addition. That is why the redirect below names four arguments.
 *
 * <h2>Why there is a diagnostic injection at HEAD as well</h2>
 * {@code handlePickItemFromEntity} returns early twice before the call this class redirects: once when
 * {@code level.getEntityOrPart(id)} is null, once when the player is not within three blocks. A redirect
 * cannot see either return, so a pick that is silently dropped is indistinguishable from a pick that was
 * never dispatched - which is exactly the question left open by the c2me failure recorded in
 * probe/evidence/CORPUS-COMBINATION-2026-10-30.md (76/76 events, the entity drive observing nothing, and a
 * pick sent from 1.02 blocks client-side and 1.09 server-side).
 *
 * <p>The HEAD injection is OFF unless {@code -Dforbric.pickdiag=true}. It prints to stdout rather than
 * calling anything in the probe, because a production module must not depend on the harness; and being
 * opt-in keeps the default path byte-for-byte the behaviour every gate has measured.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerImplMixin {
    @Shadow
    public ServerPlayer player;

    @Shadow
    private void tryPickItem(ItemStack stack) {
        throw new AssertionError();
    }

    @Inject(method = "handlePickItemFromEntity", at = @At("HEAD"))
    private void forbric$diagnosePickItemFromEntity(
            net.minecraft.network.protocol.game.ServerboundPickItemFromEntityPacket packet, CallbackInfo ci) {
        if (!Boolean.getBoolean("forbric.pickdiag")) {
            return;
        }

        ServerLevel level = this.player.level();
        Entity entity = level.getEntityOrPart(packet.id());
        String nearness = entity == null
                ? "n/a"
                : (this.player.isWithinEntityInteractionRange(entity, 3.0D) ? "in-range" : "OUT-OF-RANGE");

        System.out.println("[forbric-pickdiag] handlePickItemFromEntity reached=true id=" + packet.id()
                + " resolved=" + (entity != null)
                + " range=" + nearness
                + " player=" + String.format(java.util.Locale.ROOT, "%.2f,%.2f,%.2f",
                        this.player.getX(), this.player.getY(), this.player.getZ())
                + " entity=" + (entity == null ? "none" : String.format(java.util.Locale.ROOT, "%.2f,%.2f,%.2f",
                        entity.getX(), entity.getY(), entity.getZ())));
    }

    /**
     * Which exit was taken. The head injection can only show that the method was entered; this one shows whether
     * the redirected call happened before the method left. Under c2me two packets entered the handler and only one
     * reached getPickResult(), while the head check said both were resolvable and in range - so the question is
     * which return the other packet left through, and a RETURN injection plus the redirect's own record answers it
     * without guessing.
     */
    @Inject(method = "handlePickItemFromEntity", at = @At("RETURN"))
    private void forbric$diagnosePickItemFromEntityReturn(
            net.minecraft.network.protocol.game.ServerboundPickItemFromEntityPacket packet, CallbackInfo ci) {
        if (!Boolean.getBoolean("forbric.pickdiag")) {
            return;
        }

        boolean reachedRedirect = forbric$lastRedirectEntityId == packet.id();
        System.out.println("[forbric-pickdiag] returned id=" + packet.id()
                + " reachedRedirect=" + reachedRedirect);
    }

    /** Last entity id the redirect saw, so the RETURN probe can tell whether that call was reached. */
    private static int forbric$lastRedirectEntityId = Integer.MIN_VALUE;
    @Redirect(method = "handlePickItemFromBlock",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/state/BlockState;getCloneItemStack(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/LevelReader;ZLnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/item/ItemStack;"))
    private ItemStack forbric$pickItemFromBlock(BlockState state, BlockPos pos, LevelReader level,
            boolean includeData, Player player) {
        ItemStack stack = PlayerPickItemEvents.BLOCK.invoker()
                .onPickItemFromBlock((ServerPlayer) player, pos, state, includeData);

        if (stack == null) {
            return state.getCloneItemStack(pos, level, includeData, player);
        }

        if (!stack.isEmpty()) {
            this.tryPickItem(stack);
        }

        return ItemStack.EMPTY;
    }

    @Redirect(method = "handlePickItemFromEntity",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;getPickResult()Lnet/minecraft/world/item/ItemStack;"))
    private ItemStack forbric$pickItemFromEntity(Entity entity) {
        // requestIncludeData is false on this path: a @Redirect handler receives only the redirected call's
        // arguments, so the packet carrying includeData is not reachable. Named as a divergence, not guessed.
        if (Boolean.getBoolean("forbric.pickdiag")) {
            forbric$lastRedirectEntityId = entity.getId();
            System.out.println("[forbric-pickdiag] redirect getPickResult reached=true entity="
                    + entity.getType() + " id=" + entity.getId());
        }

        ItemStack stack = PlayerPickItemEvents.ENTITY.invoker().onPickItemFromEntity(this.player, entity, false);

        if (Boolean.getBoolean("forbric.pickdiag")) {
            System.out.println("[forbric-pickdiag] redirect invoker returned=" + (stack == null ? "null" : stack.toString()));
        }

        if (stack == null) {
            return entity.getPickResult();
        }

        if (!stack.isEmpty()) {
            this.tryPickItem(stack);
        }

        return ItemStack.EMPTY;
    }
}
