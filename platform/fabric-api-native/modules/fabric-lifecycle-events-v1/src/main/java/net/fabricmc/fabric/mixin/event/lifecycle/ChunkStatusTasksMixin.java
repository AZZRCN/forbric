package net.fabricmc.fabric.mixin.event.lifecycle;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.WorldGenContext;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.impl.event.lifecycle.FullChunkStatusEventTracker;

/**
 * Reports the promotions a freshly generated chunk goes through on its way to being accessible.
 *
 * <p>Companion to {@code ChunkHolderMixin}: that one covers the transitions {@code updateFutures} and
 * {@code demoteFullChunk} drive, this one covers the chunk that becomes available straight out of
 * generation, where no ticket update runs at all.
 *
 * <h2>What is NOT here, and why</h2>
 * Upstream's version of this class also fires {@code CHUNK_LOAD} and {@code CHUNK_GENERATE} at the same
 * TAIL. This port does not: the module dispatches those two from NeoForge's own {@code ChunkEvent.Load},
 * which the acceptance run already observes. Firing them from both places would deliver each event twice,
 * and a doubled event would quietly change every listener's counters - a far worse failure than leaving the
 * firing to the one place that already proves it works.
 */
@Mixin(ChunkStatusTasks.class)
abstract class ChunkStatusTasksMixin {
    @Unique
    private static final FullChunkStatus[] fabric_FULL_CHUNK_STATUSES = FullChunkStatus.values();

    @Inject(method = "lambda$full$0", at = @At("TAIL"))
    private static void onChunkLoad(ChunkAccess chunk, WorldGenContext worldGenContext,
            GenerationChunkHolder chunkHolder, CallbackInfoReturnable<ChunkAccess> callbackInfoReturnable) {
        LevelChunk levelChunk = (LevelChunk) callbackInfoReturnable.getReturnValue();

        if (levelChunk == null || !(chunkHolder instanceof FullChunkStatusEventTracker tracker)) {
            return;
        }

        // A chunk that becomes accessible from being completely unloaded only reaches this method when the
        // holder was already pushed to at least that full status - so walk every step it skipped.
        for (int i = tracker.fabric_getCurrentEventFullChunkStatus().ordinal();
                i < chunkHolder.getFullStatus().ordinal(); i++) {
            FullChunkStatus oldStatus = fabric_FULL_CHUNK_STATUSES[i];
            FullChunkStatus newStatus = fabric_FULL_CHUNK_STATUSES[i + 1];

            ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE.invoker()
                    .onFullChunkStatusChange(worldGenContext.level(), levelChunk, oldStatus, newStatus);
            tracker.fabric_setCurrentEventFullChunkStatus(newStatus);
        }
    }
}
