package net.fabricmc.fabric.mixin.event.lifecycle.client;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientBlockEntityEvents;

/**
 * The client half of {@code ClientBlockEntityEvents.BLOCK_ENTITY_LOAD}.
 *
 * <h2>Why a client-only mixin</h2>
 * A common mixin that mentions {@code ClientLevel} makes a dedicated server try to load a client class - the
 * run logs carry {@code NeoForgeDevDistCleaner: Attempted to load class
 * net.minecraft.client.multiplayer.ClientLevel which is not present on the dedicated server} for exactly this
 * reason. Splitting the half into its own config keeps the server jar free of the reference.
 *
 * <h2>Only the load anchor</h2>
 * {@code BLOCK_ENTITY_UNLOAD} stays refused, and the reason is measured: neither a local
 * {@code ClientLevel.setBlockAndUpdate} (which creates no block entity at all) nor a server-side
 * {@code /setblock} replacing it produced an unload, and the one path that could report it - the
 * {@code Map.remove} discard inside {@code LevelChunk.getBlockEntity} - already carries the server half's
 * {@code @Redirect}, which Mixin refuses to duplicate (it logged {@code @Redirect conflict. Skipping ...
 * LevelChunkClientMixin}).
 */
@Mixin(LevelChunk.class)
abstract class LevelChunkClientMixin {
    @Shadow
    public abstract Level getLevel();

    @ModifyExpressionValue(
            method = "setBlockEntity",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private <V> V fabric$onLoadBlockEntity(V removedBlockEntity, BlockEntity blockEntity) {
        if (blockEntity != null && blockEntity != removedBlockEntity
                && this.getLevel() instanceof ClientLevel clientLevel) {
            ClientBlockEntityEvents.BLOCK_ENTITY_LOAD.invoker().onLoad(blockEntity, clientLevel);
        }

        return removedBlockEntity;
    }
}