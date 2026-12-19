package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client entity lifecycle events.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #ENTITY_LOAD}</td><td>{@code EntityJoinLevelEvent}</td>
 *       <td>{@code ClientLevel.addEntity} (patched line 547)</td>
 *       <td><b>no</b>, same shape as the server side</td></tr>
 *   <tr><td>{@link #ENTITY_UNLOAD}</td><td>{@code EntityLeaveLevelEvent}</td>
 *       <td>{@code ClientLevel$EntityCallbacks.onTrackingEnd} (patched line 1305)</td>
 *       <td><b>no</b>, fires after the entity has left</td></tr>
 * </table>
 *
 * <p>The divergences are the same two as the server side and have the same causes; see
 * {@code net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents}. Upstream fires
 * {@code ENTITY_LOAD} at the TAIL of {@code ClientLevel$EntityCallbacks.onTrackingStart} and
 * {@code ENTITY_UNLOAD} at the HEAD of {@code onTrackingEnd}; NeoForge posts its events at the
 * head of {@code addEntity} and the tail of {@code onTrackingEnd} respectively.
 */
public final class ClientEntityEvents {
	private ClientEntityEvents() {
	}

	/**
	 * Called when an Entity is loaded into a ClientLevel.
	 *
	 * <p>When this event is called, the entity is not yet in the level's entity section on
	 * Forbric.
	 */
	public static final Event<ClientEntityEvents.Load> ENTITY_LOAD = EventFactory.createArrayBacked(ClientEntityEvents.Load.class, callbacks -> (entity, level) -> {
		for (Load callback : callbacks) {
			callback.onLoad(entity, level);
		}
	});

	/**
	 * Called when an Entity is about to be unloaded from a ClientLevel.
	 *
	 * <p>This event is called before the entity is unloaded from the level.
	 *
	 * <p>See the class Javadoc: on Forbric the entity has already left.
	 */
	public static final Event<ClientEntityEvents.Unload> ENTITY_UNLOAD = EventFactory.createArrayBacked(ClientEntityEvents.Unload.class, callbacks -> (entity, level) -> {
		for (Unload callback : callbacks) {
			callback.onUnload(entity, level);
		}
	});

	@FunctionalInterface
	public interface Load {
		void onLoad(Entity entity, ClientLevel level);
	}

	@FunctionalInterface
	public interface Unload {
		void onUnload(Entity entity, ClientLevel level);
	}
}
