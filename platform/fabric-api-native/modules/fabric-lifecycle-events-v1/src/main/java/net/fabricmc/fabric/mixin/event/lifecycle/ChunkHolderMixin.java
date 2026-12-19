package net.fabricmc.fabric.mixin.event.lifecycle;

import static net.minecraft.server.level.FullChunkStatus.BLOCK_TICKING;
import static net.minecraft.server.level.FullChunkStatus.ENTITY_TICKING;
import static net.minecraft.server.level.FullChunkStatus.FULL;
import static net.minecraft.server.level.FullChunkStatus.INACCESSIBLE;

import java.util.concurrent.Executor;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.impl.event.lifecycle.FullChunkStatusEventTracker;

/**
 * Fires {@link ServerChunkEvents#FULL_CHUNK_STATUS_CHANGE} at the moments the host actually changes a
 * chunk's full status.
 *
 * <h2>Why this file exists at all (2026-10-24)</h2>
 * The event was refused for weeks, and the refusal named the right candidates and then drew the wrong
 * conclusion. It said: "NeoForge has no event carrying a chunk and a FullChunkStatus pair;
 * {@code ChunkTicketLevelUpdatedEvent} carries a ticket level and fires from
 * {@code ChunkMap.updateChunkScheduling}, before the futures that actually change the full status complete,
 * so the transitions would be reported at the wrong time and in the wrong order and there would be no
 * LevelChunk to pass".
 *
 * <p>Every sentence of that is <b>true</b>, including the last one - and the error was concluding from it
 * that the event could not be provided. {@code javap} shows the host offers exactly the four places upstream
 * Fabric hooks: {@code updateFutures} at the three {@code addSaveDependency} calls (ordinals 0, 1, 2),
 * {@code demoteFullChunk} at HEAD, and {@code ChunkStatusTasks.lambda$full$0} at TAIL.
 *
 * <h2>What is ported and what is deliberately not</h2>
 * Upstream's {@code ChunkStatusTasksMixin} does two jobs: it fires {@code CHUNK_LOAD}/{@code CHUNK_GENERATE}
 * and it reports the promotions that happen after generation. This port keeps <b>only</b> the second job,
 * because this module already dispatches {@code CHUNK_LOAD} and {@code CHUNK_GENERATE} from NeoForge's own
 * {@code ChunkEvent.Load} - firing them from here as well would double-fire them, and a doubled event is
 * worse than a missing one.
 *
 * <h2>The three {@code updateFutures} ordinals</h2>
 * {@code addSaveDependency} is called three times in that method, once after each promotion future is
 * attached; shifting AFTER each call means the block runs once the futures for that step exist. Ordinals
 * rather than another anchor because the three calls are byte-identical in shape and only their order tells
 * them apart - which is also why the checks below compare against the tracked status instead of assuming
 * "this is the promotion step".
 */
@Mixin(ChunkHolder.class)
public abstract class ChunkHolderMixin extends GenerationChunkHolder implements FullChunkStatusEventTracker {
    @Shadow
    @Final
    private LevelHeightAccessor levelHeightAccessor;

    @Shadow
    private int oldTicketLevel;

    @Unique
    private static final FullChunkStatus[] fabric_FULL_CHUNK_STATUSES = FullChunkStatus.values();

    @Unique
    private FullChunkStatus fabric_currentEventFullChunkStatus = INACCESSIBLE;

    private ChunkHolderMixin(ChunkPos pos) {
        super(pos);
    }

    /** INACCESSIBLE -> FULL for chunks that are immediately loaded and available. */
    @Inject(method = "updateFutures",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkHolder;addSaveDependency(Ljava/util/concurrent/CompletableFuture;)V",
                    shift = At.Shift.AFTER, ordinal = 0))
    private void updateFutures$inaccessibleToFull(ChunkMap chunkMap, Executor executor, CallbackInfo ci) {
        if (this.getChunkIfPresentUnchecked(ChunkStatus.FULL) instanceof LevelChunk chunk
                && this.fabric_currentEventFullChunkStatus == INACCESSIBLE) {
            ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE.invoker()
                    .onFullChunkStatusChange((ServerLevel) this.levelHeightAccessor, chunk, INACCESSIBLE, FULL);
            this.fabric_currentEventFullChunkStatus = FULL;
        }
    }

    /** FULL -> BLOCK_TICKING. */
    @Inject(method = "updateFutures",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkHolder;addSaveDependency(Ljava/util/concurrent/CompletableFuture;)V",
                    shift = At.Shift.AFTER, ordinal = 1))
    private void updateFutures$fullToBlockTicking(ChunkMap chunkMap, Executor executor, CallbackInfo ci) {
        if (this.fabric_currentEventFullChunkStatus == FULL) {
            ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE.invoker()
                    .onFullChunkStatusChange((ServerLevel) this.levelHeightAccessor,
                            (LevelChunk) this.getChunkIfPresentUnchecked(ChunkStatus.FULL), FULL, BLOCK_TICKING);
            this.fabric_currentEventFullChunkStatus = BLOCK_TICKING;
        }
    }

    /** BLOCK_TICKING -> ENTITY_TICKING. */
    @Inject(method = "updateFutures",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkHolder;addSaveDependency(Ljava/util/concurrent/CompletableFuture;)V",
                    shift = At.Shift.AFTER, ordinal = 2))
    private void updateFutures$blockTickingToEntityTicking(ChunkMap chunkMap, Executor executor, CallbackInfo ci) {
        if (this.fabric_currentEventFullChunkStatus == BLOCK_TICKING) {
            ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE.invoker()
                    .onFullChunkStatusChange((ServerLevel) this.levelHeightAccessor,
                            (LevelChunk) this.getChunkIfPresentUnchecked(ChunkStatus.FULL), BLOCK_TICKING,
                            ENTITY_TICKING);
            this.fabric_currentEventFullChunkStatus = ENTITY_TICKING;
        }
    }

    /** Every demotion step, one event per status the chunk falls through. */
    @Inject(method = "demoteFullChunk", at = @At("HEAD"))
    private void decreaseLevel(ChunkMap chunkMap, FullChunkStatus target, CallbackInfo ci) {
        FullChunkStatus previous = ChunkLevel.fullStatus(this.oldTicketLevel);
        ServerLevel serverLevel = (ServerLevel) this.levelHeightAccessor;

        for (int i = previous.ordinal(); i > target.ordinal(); i--) {
            FullChunkStatus oldStatus = fabric_FULL_CHUNK_STATUSES[i];
            FullChunkStatus newStatus = fabric_FULL_CHUNK_STATUSES[i - 1];

            if (this.fabric_currentEventFullChunkStatus.isOrAfter(oldStatus)) {
                ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE.invoker()
                        .onFullChunkStatusChange(serverLevel,
                                (LevelChunk) this.getChunkIfPresentUnchecked(ChunkStatus.FULL), oldStatus,
                                newStatus);
                this.fabric_currentEventFullChunkStatus = newStatus;
            }
        }
    }

    @Override
    public void fabric_setCurrentEventFullChunkStatus(FullChunkStatus chunkStatus) {
        this.fabric_currentEventFullChunkStatus = chunkStatus;
    }

    @Override
    public FullChunkStatus fabric_getCurrentEventFullChunkStatus() {
        return this.fabric_currentEventFullChunkStatus;
    }
}
