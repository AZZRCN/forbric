package net.fabricmc.fabric.mixin.event.lifecycle;

import java.util.Map;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.impl.event.lifecycle.ClientBlockEntityDispatcher;

/**
 * Fires {@link ServerBlockEntityEvents#BLOCK_ENTITY_LOAD} / {@code UNLOAD} when a chunk's block-entity map
 * gains or loses an entry, and hands the same UNLOAD moments to the client half.
 *
 * <h2>Why a mixin (2026-10-24)</h2>
 * Both server events were refused, and the refusal was about <b>events</b>: the host announces chunks loading and
 * unloading, not individual block entities appearing and disappearing inside one. The class that owns that map
 * is {@code LevelChunk}, and the deployed jar has exactly the four places upstream hooks:
 *
 * <pre>
 *   setBlockEntity             Map.put                      -> LOAD
 *   setBlockEntity             BlockEntity.setRemoved()      -> UNLOAD of the replaced entry
 *   removeBlockEntity          BlockEntity.setRemoved()      -> UNLOAD
 *   getBlockEntity(pos, type)  Map.remove (after createBlockEntity) -> UNLOAD of a discarded entry
 * </pre>
 *
 * <p>The fourth one is not an edge case: it is the path a block entity takes when its block is replaced by a
 * non-block-entity block without going through {@code removeBlockEntity}, which is common. Porting three of
 * four would have produced an event that fires often enough to look implemented and misses a common unload, so
 * all four are here.
 *
 * <h2>The same three UNLOAD sites feed the client half, through a common dispatcher (2026-10-25)</h2>
 * Upstream fires {@code ClientBlockEntityEvents} from the same three UNLOAD instructions, guarded by
 * {@code getLevel() instanceof ClientLevel}. A common mixin cannot name {@code ClientLevel} - that makes a
 * dedicated server load a client class - so each handler routes by SIDE instead:
 *
 * <pre>
 *   level instanceof ServerLevel -> ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD
 *   level.isClientSide()         -> ClientBlockEntityDispatcher.onUnload(...)
 * </pre>
 *
 * <p>{@link ClientBlockEntityDispatcher} names no client type. On a dedicated server nothing installs its
 * hook and the call is a no-op; on a client, {@code ClientBindings.installClient()} installs the real
 * dispatch, which is where the {@code ClientLevel} cast lives. The CLIENT LOAD half stays in
 * {@code net.fabricmc.fabric.mixin.event.lifecycle.client.LevelChunkClientMixin}, because that mixin already
 * carries the client-only cast and needs no common indirection.
 *
 * <h2>Why the discard site is an ordinal, not a slice</h2>
 * Upstream slices from the createBlockEntity call, but in 26.2 that call is not in this overload at all:
 * javap shows the two-arg getBlockEntity removing from {@code blockEntities} at offset 30 (the
 * stale/discarded entity) and then from {@code pendingBlockEntities} at 47 (a promotion, not a discard). The
 * first remove is exactly the path to report, and naming it by ordinal says so without depending on a call
 * that moved.
 */
@Mixin(LevelChunk.class)
abstract class LevelChunkMixin {
    @Shadow
    public abstract Level getLevel();

    @ModifyExpressionValue(
            method = "setBlockEntity",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private <V> V fabric$onLoadBlockEntity(V removedBlockEntity, BlockEntity blockEntity) {
        // Only report a load when the entry actually changed: setBlockEntity is also called to refresh an
        // existing entity, and reporting that as a load would double every load in a listener's counters.
        if (blockEntity != null && blockEntity != removedBlockEntity
                && this.getLevel() instanceof ServerLevel serverLevel) {
            ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.invoker().onLoad(blockEntity, serverLevel);
        }

        return removedBlockEntity;
    }

    @Inject(method = "setBlockEntity",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/entity/BlockEntity;setRemoved()V",
                    shift = At.Shift.AFTER))
    private void fabric$onReplaceBlockEntity(BlockEntity blockEntity, CallbackInfo info,
            @Local(name = "previousEntry") BlockEntity previousEntry) {
        this.fabric$dispatchUnload(previousEntry);
    }

    // ORDINAL 0, not a slice. Upstream slices from the createBlockEntity call, but in 26.2 that call is not in
    // this overload at all: javap shows the two-arg getBlockEntity removing from `blockEntities` at offset 30
    // (the stale/discarded entity) and then from `pendingBlockEntities` at 47 (a promotion, not a discard). The
    // first remove is exactly the path to report, and naming it by ordinal says so without depending on a call
    // that moved.
    @Redirect(method = "getBlockEntity(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;",
                    ordinal = 0))
    private <K, V> Object fabric$onDiscardBlockEntity(Map<K, V> map, K key) {
        @Nullable V removed = map.remove(key);

        if (removed instanceof BlockEntity blockEntity) {
            this.fabric$dispatchUnload(blockEntity);
        }

        return removed;
    }

    @Inject(method = "removeBlockEntity",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/entity/BlockEntity;setRemoved()V"))
    private void fabric$onRemoveBlockEntity(BlockPos pos, CallbackInfo ci,
            @Local(name = "removeThis") @Nullable BlockEntity removeThis) {
        this.fabric$dispatchUnload(removeThis);
    }

    /**
     * The one place the side split happens, so the three sites cannot drift apart.
     *
     * <p>No client type is named here - see {@link ClientBlockEntityDispatcher}.
     */
    @Unique
    private void fabric$dispatchUnload(@Nullable BlockEntity blockEntity) {
        if (blockEntity == null) {
            return;
        }

        Level level = this.getLevel();

        if (level instanceof ServerLevel serverLevel) {
            ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.invoker().onUnload(blockEntity, serverLevel);
        } else if (level.isClientSide()) {
            ClientBlockEntityDispatcher.onUnload(blockEntity, level);
        }
    }
}
