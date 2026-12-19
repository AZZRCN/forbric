package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client chunk lifecycle events.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #CHUNK_LOAD}</td><td>{@code ChunkEvent.Load}</td>
 *       <td>{@code ClientChunkCache.replaceWithPacketData} (patched line 128)</td>
 *       <td><b>yes</b></td></tr>
 *   <tr><td>{@link #CHUNK_UNLOAD}</td><td>{@code ChunkEvent.Unload}</td>
 *       <td>{@code ClientChunkCache.drop} (patched line 67)</td><td><b>yes</b></td></tr>
 * </table>
 *
 * <p>Both NeoForge posts are from the same two {@code ClientChunkCache} methods that upstream's
 * {@code ClientChunkCacheMixin} injects into, and each carries the {@link LevelChunk} the client
 * just installed or is about to drop. The client cache also raises {@code ChunkEvent.Load} for
 * chunks created from the client's own empty-chunk path; upstream raises its event from the same
 * method, so the set of chunks is the same.
 *
 * <p>{@code ChunkEvent.Load} carries a {@code LevelAccessor}. This implementation converts it to
 * {@link ClientLevel} and <b>skips the event</b> if the accessor is not a {@code ClientLevel},
 * because that can only mean a server level arrived on a client listener path — an event bus
 * listener registered from the wrong side. Skipping silently would be exactly the failure this
 * project refuses, so the skip is printed once per distinct cause.
 */
public final class ClientChunkEvents {
	private ClientChunkEvents() {
	}

	/**
	 * Called when a chunk is loaded into a ClientLevel.
	 *
	 * <p>When this event is called, the chunk is already in the level.
	 */
	public static final Event<ClientChunkEvents.Load> CHUNK_LOAD = EventFactory.createArrayBacked(ClientChunkEvents.Load.class, callbacks -> (clientLevel, chunk) -> {
		for (Load callback : callbacks) {
			callback.onChunkLoad(clientLevel, chunk);
		}
	});

	/**
	 * Called when a chunk is about to be unloaded from a ClientLevel.
	 *
	 * <p>When this event is called, the chunk is still present in the level.
	 */
	public static final Event<ClientChunkEvents.Unload> CHUNK_UNLOAD = EventFactory.createArrayBacked(ClientChunkEvents.Unload.class, callbacks -> (clientLevel, chunk) -> {
		for (Unload callback : callbacks) {
			callback.onChunkUnload(clientLevel, chunk);
		}
	});

	@FunctionalInterface
	public interface Load {
		void onChunkLoad(ClientLevel level, LevelChunk chunk);
	}

	@FunctionalInterface
	public interface Unload {
		void onChunkUnload(ClientLevel level, LevelChunk chunk);
	}
}
