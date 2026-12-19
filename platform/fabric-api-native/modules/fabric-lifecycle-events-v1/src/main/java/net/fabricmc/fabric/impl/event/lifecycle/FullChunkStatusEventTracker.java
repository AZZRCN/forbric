package net.fabricmc.fabric.impl.event.lifecycle;

import net.minecraft.server.level.FullChunkStatus;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;

/**
 * Tracks the last {@code FULL_CHUNK_STATUS_CHANGE} status a chunk holder reported.
 *
 * <p>Mixin adds this interface to {@code ChunkHolder} because the mixin class declares it; there is no
 * access-widener line for it, and none is needed - Mixin rewrites the target's interface list itself.
 *
 * <p>Why the state has to live on the holder rather than in a map here: the promotions are reported from
 * three different places ({@code updateFutures} at three ordinals, and {@code ChunkStatusTasks.full} for
 * chunks that become accessible straight after generation), and a map keyed by position would have to be
 * kept in step with chunk replacement and unloading. Upstream keeps it on the holder for the same reason.
 */
public interface FullChunkStatusEventTracker {
    void fabric_setCurrentEventFullChunkStatus(FullChunkStatus chunkStatus);

    FullChunkStatus fabric_getCurrentEventFullChunkStatus();
}
