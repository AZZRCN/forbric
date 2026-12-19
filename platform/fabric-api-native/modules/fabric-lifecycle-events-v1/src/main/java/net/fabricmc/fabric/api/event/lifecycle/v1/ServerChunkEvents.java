package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Chunk lifecycle events on the server.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #CHUNK_LOAD}</td><td>{@code ChunkEvent.Load}</td>
 *       <td>{@code ChunkStatusTasks.full} (patched line 210)</td><td><b>nearly</b></td></tr>
 *   <tr><td>{@link #CHUNK_GENERATE}</td><td>derived from {@code ChunkEvent.Load}</td>
 *       <td>same</td><td><b>yes</b>, by construction</td></tr>
 *   <tr><td>{@link #CHUNK_UNLOAD}</td><td>{@code ChunkEvent.Unload}</td>
 *       <td>{@code ChunkMap.scheduleUnload} (patched line 528)</td><td><b>yes</b></td></tr>
 *   <tr><td>{@link #FULL_CHUNK_STATUS_CHANGE}</td><td>none</td><td>-</td>
 *       <td><b>not wired</b></td></tr>
 * </table>
 *
 * <h2>{@link #CHUNK_LOAD}: same method, a few instructions earlier</h2>
 * Upstream injects at {@code @At("TAIL")} of {@code ChunkStatusTasks.lambda$full$0}, which is the
 * lambda body NeoForge patches at line 210. NeoForge posts {@code ChunkEvent.Load} inside that
 * same body, after {@code levelChunk.setUnsavedListener(...)} (line 209) and before the
 * {@code finally} that clears {@code holder.currentlyLoading}. So the chunk is a fully built,
 * registered {@link LevelChunk} at both points and the thread is identical (the chunk's
 * {@code mainThreadExecutor}); what differs is that upstream fires after the lambda returns and
 * NeoForge fires before the last two instructions of it. Nothing in the listener contract is
 * affected, and the difference is reported once at runtime for the record.
 *
 * <h2>{@link #CHUNK_GENERATE} is derived, not mapped</h2>
 * Upstream fires it from the same injection when {@code generated} is true, where
 * {@code generated = !(chunk instanceof ImposterProtoChunk)}. NeoForge's
 * {@code ChunkEvent.Load.isNewChunk()} is computed at the same place from the same expression
 * ({@code !(protoChunk instanceof ImposterProtoChunk)}), so {@code isNewChunk()} is exactly the
 * upstream {@code generated} flag. This event is deprecated upstream and retained because mods
 * still use it.
 *
 * <h2>{@link #FULL_CHUNK_STATUS_CHANGE}: no firing point, and an approximation would be worse</h2>
 * Upstream derives the transition from {@code ChunkHolder.updateFutures} and
 * {@code ChunkHolder.demoteFullChunk}, and carries the <b>chunk instance</b> and the exact
 * {@code oldStatus -> newStatus} pair. NeoForge 26.2.0.88 has
 * {@code ChunkTicketLevelUpdatedEvent}, which carries a <i>ticket level</i> and not a chunk, and
 * fires from {@code ChunkMap.updateChunkScheduling} — before the futures that actually change
 * the full status have completed. Deriving "FULL then BLOCK_TICKING" from ticket levels would
 * report transitions in the wrong order and at the wrong time, and there is no
 * {@link LevelChunk} to hand the listener. Listening to this event throws rather than lying.
 */
public final class ServerChunkEvents {
	private ServerChunkEvents() {
	}

	/**
	 * Called when a chunk is loaded into a ServerLevel.
	 *
	 * <p>When this event is called, the chunk is already in the level.
	 *
	 * <p>Note that this event is not called for chunks that become accessible without previously
	 * being unloaded.
	 *
	 * @see ServerChunkEvents#FULL_CHUNK_STATUS_CHANGE
	 */
	public static final Event<ServerChunkEvents.Load> CHUNK_LOAD = EventFactory.createArrayBacked(ServerChunkEvents.Load.class, callbacks -> (serverLevel, chunk, generated) -> {
		for (Load callback : callbacks) {
			callback.onChunkLoad(serverLevel, chunk, generated);
		}
	});

	/**
	 * Called when a newly generated chunk is loaded into a ServerLevel.
	 *
	 * <p>When this event is called, the chunk is already in the level.
	 *
	 * @deprecated use {@link ServerChunkEvents#CHUNK_LOAD} directly instead
	 */
	@Deprecated
	public static final Event<ServerChunkEvents.Generate> CHUNK_GENERATE = EventFactory.createArrayBacked(ServerChunkEvents.Generate.class, callbacks -> (serverLevel, chunk) -> {
		for (Generate callback : callbacks) {
			callback.onChunkGenerate(serverLevel, chunk);
		}
	});

	/**
	 * Called when a chunk is unloaded from a ServerLevel.
	 *
	 * <p>When this event is called, the chunk is still present in the level.
	 *
	 * <p>Note that the server typically unloads chunks when the chunk's load level goes above
	 * {@link ChunkLevel#MAX_LEVEL} (and not immediately when the chunk becomes inaccessible). To
	 * know when a chunk first becomes inaccessible, see
	 * {@link ServerChunkEvents#FULL_CHUNK_STATUS_CHANGE}.
	 */
	public static final Event<ServerChunkEvents.Unload> CHUNK_UNLOAD = EventFactory.createArrayBacked(ServerChunkEvents.Unload.class, callbacks -> (serverLevel, chunk) -> {
		for (Unload callback : callbacks) {
			callback.onChunkUnload(serverLevel, chunk);
		}
	});

	/**
	 * Called when a chunk's actual ticking behavior is about to align with its updated
	 * {@link FullChunkStatus}.
	 *
	 * <p>When this event is being called:
	 * <ul>
	 * <li>The chunk's {@link LevelChunk#getFullStatus()} has already changed.</li>
	 * <li>Entities within the chunk are not guaranteed to be accessible.</li>
	 * <li>The chunk's corresponding full chunk status future in {@link ChunkHolder} is not
	 * guaranteed to be done.</li>
	 * <li>When transitioning from {@link FullChunkStatus#INACCESSIBLE} to
	 * {@link FullChunkStatus#FULL}, calling
	 * {@link ServerChunkCache#getChunkFuture(int, int, ChunkStatus, boolean)} to fetch the current
	 * chunk at {@link ChunkStatus#FULL} status results in undefined behavior.</li>
	 * </ul>
	 *
	 * <p><b>Wired 2026-10-24, through two mixins rather than a host event.</b> NeoForge really has no
	 * event carrying a chunk and a status pair, and deriving one from {@code ChunkTicketLevelUpdatedEvent}
	 * really would report the transitions at the wrong time, in the wrong order, and with no
	 * {@code LevelChunk} to hand over - that analysis was correct. What it got wrong was concluding that the
	 * event could not therefore be provided: the host has the four places upstream Fabric hooks, and
	 * {@code ChunkHolderMixin} + {@code ChunkStatusTasksMixin} now use them (promotions at the three
	 * {@code addSaveDependency} calls and after generation; one event per demotion step).
	 */
	public static final Event<FullChunkStatusChange> FULL_CHUNK_STATUS_CHANGE =
			EventFactory.createArrayBacked(FullChunkStatusChange.class,
					listeners -> (level, chunk, oldStatus, newStatus) -> {
						for (FullChunkStatusChange listener : listeners) {
							listener.onFullChunkStatusChange(level, chunk, oldStatus, newStatus);
						}
					});

	@FunctionalInterface
	public interface Load {
		void onChunkLoad(ServerLevel level, LevelChunk chunk, boolean generated);
	}

	@FunctionalInterface
	public interface Generate {
		void onChunkGenerate(ServerLevel level, LevelChunk chunk);
	}

	@FunctionalInterface
	public interface Unload {
		void onChunkUnload(ServerLevel level, LevelChunk chunk);
	}

	@FunctionalInterface
	public interface FullChunkStatusChange {
		void onFullChunkStatusChange(ServerLevel level, LevelChunk chunk, FullChunkStatus oldChunkStatus, FullChunkStatus newChunkStatus);
	}
}
