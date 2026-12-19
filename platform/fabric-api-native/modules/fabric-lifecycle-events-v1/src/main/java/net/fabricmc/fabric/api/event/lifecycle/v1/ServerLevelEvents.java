package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Per-level lifecycle events on the server.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #LOAD}</td><td>{@code LevelEvent.Load}</td>
 *       <td>{@code MinecraftServer.createLevels} (patched lines 439, 474)</td><td><b>yes</b></td></tr>
 *   <tr><td>{@link #UNLOAD}</td><td>{@code LevelEvent.Unload}</td>
 *       <td>{@code MinecraftServer.stopServer} (patched line 682)</td>
 *       <td><b>no</b> - see below</td></tr>
 * </table>
 *
 * <h2>{@link #LOAD} is exact, and it is worth saying why</h2>
 * Upstream fires from {@code MinecraftServerMixin.onLoadWorld}, a {@code @WrapOperation} on the
 * {@code Map.put} in {@code createLevels}, <b>after</b> the {@code put} and before the next
 * level. NeoForge posts {@code LevelEvent.Load} from the patched {@code createLevels} at exactly
 * that position — line 439 for the overworld, line 474 for each other dimension. The level is in
 * {@code server.getAllLevels()} at both points, which is the property upstream's Javadoc
 * promises ("this can be used to load level specific metadata or initialize a
 * {@link SavedData} on a server level").
 *
 * <h2>{@link #UNLOAD} fires after {@code close()}, not before it</h2>
 * Upstream fires from {@code @At("INVOKE", target = "ServerLevel;close()V")}, which in Mixin
 * semantics is <b>before</b> the {@code close()} call. NeoForge posts {@code LevelEvent.Unload}
 * from the patched {@code stopServer} loop <b>after</b> {@code level.close()} (the post is the
 * last statement of the iteration, whereas the injector's target call precedes it). A listener
 * that touches level state on unload therefore sees a closed level on Forbric and an open one on
 * Fabric. This is reported once at runtime when the event is first wired. It is still wired
 * rather than refused because the event's identity — "this level is going away, one event per
 * level" — is correct and the ordering inside {@code stopServer} is otherwise preserved.
 */
public final class ServerLevelEvents {
	/**
	 * Called just after a level is loaded by a Minecraft server.
	 *
	 * <p>This can be used to load level specific metadata or initialize a {@link SavedData} on a
	 * server level.
	 */
	public static final Event<Load> LOAD = EventFactory.createArrayBacked(Load.class, callbacks -> (server, level) -> {
		for (Load callback : callbacks) {
			callback.onLevelLoad(server, level);
		}
	});

	/**
	 * Called before a level is unloaded by a Minecraft server.
	 *
	 * <p>This typically occurs after a server has {@link ServerLifecycleEvents#SERVER_STOPPING
	 * started shutting down}. Mods which allow dynamic level (un)registration should call this
	 * event so mods can let go of level handles when a level is removed.
	 *
	 * <p>See the class Javadoc: on Forbric the level has already been closed when this fires.
	 */
	public static final Event<Unload> UNLOAD = EventFactory.createArrayBacked(Unload.class, callbacks -> (server, level) -> {
		for (Unload callback : callbacks) {
			callback.onLevelUnload(server, level);
		}
	});

	@FunctionalInterface
	public interface Load {
		void onLevelLoad(MinecraftServer server, ServerLevel level);
	}

	@FunctionalInterface
	public interface Unload {
		void onLevelUnload(MinecraftServer server, ServerLevel level);
	}

	private ServerLevelEvents() {
	}
}
