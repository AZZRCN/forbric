package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client tick events.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>exact?</th></tr>
 *   <tr><td>{@link #START_CLIENT_TICK}</td><td>{@code ClientTickEvent.Pre}</td>
 *       <td><b>yes</b> for everything a listener can observe</td></tr>
 *   <tr><td>{@link #END_CLIENT_TICK}</td><td>{@code ClientTickEvent.Post}</td>
 *       <td><b>yes</b> for everything a listener can observe</td></tr>
 *   <tr><td>{@link #START_LEVEL_TICK}</td><td>none</td><td><b>not wired</b></td></tr>
 *   <tr><td>{@link #END_LEVEL_TICK}</td><td>none</td><td><b>not wired</b></td></tr>
 * </table>
 *
 * <h2>Client tick is exact because the tick counter is read, not written</h2>
 * Upstream injects at {@code @At("HEAD")} of {@code Minecraft.runTick} for
 * {@code START_CLIENT_TICK} and at {@code @At("TAIL")} for {@code END_CLIENT_TICK}. NeoForge posts
 * {@code ClientTickEvent.Pre}/{@code Post} around the same method body. Both are inside the same
 * iteration of the same loop, so {@code client.getTickCount()} — the one piece of mutable state a
 * listener reads here — has the same value in both, and no client state is committed between them
 * that the other platform does not commit.
 *
 * <h2>Per-level client tick has no firing point at all</h2>
 * Upstream fires {@link #START_LEVEL_TICK}/{@link #END_LEVEL_TICK} from
 * {@code ClientLevelMixin}, injecting into {@code ClientLevel.tick} with a
 * {@code @WrapOperation} guard on {@code Minecraft.level == this} — i.e. "the ticked level is the
 * current one". NeoForge 26.2.0.88 posts neither {@code LevelTickEvent} nor any other event from
 * {@code ClientLevel.tick}; its only level tick event is posted by
 * {@code MinecraftServer.tickChildren}, so it exists on a dedicated server and not on a client.
 *
 * <p>Approximating with {@code ClientTickEvent} would fire once per <b>client</b> tick regardless
 * of which level ticked, which is the same rate but the wrong subject (the events carry a
 * {@link ClientLevel}, and a client can hold two while switching dimensions). Listening throws.
 */
public final class ClientTickEvents {
	private ClientTickEvents() {
	}

	/**
	 * Called at the start of the client tick.
	 */
	public static final Event<StartTick> START_CLIENT_TICK = EventFactory.createArrayBacked(StartTick.class, callbacks -> client -> {
		for (StartTick event : callbacks) {
			event.onStartTick(client);
		}
	});

	/**
	 * Called at the end of the client tick.
	 */
	public static final Event<EndTick> END_CLIENT_TICK = EventFactory.createArrayBacked(EndTick.class, callbacks -> client -> {
		for (EndTick event : callbacks) {
			event.onEndTick(client);
		}
	});

	/**
	 * Called at the start of a ClientLevel's tick.
	 *
	 * <p><b>Not wired.</b> See the class Javadoc. Listening to this event throws.
	 */
	public static final Event<StartLevelTick> START_LEVEL_TICK = EventFactory.createArrayBacked(StartLevelTick.class,
			listeners -> level -> {
				for (StartLevelTick listener : listeners) {
					listener.onStartTick(level);
				}
			});

	/**
	 * Called at the end of a ClientLevel's tick.
	 *
	 * <p>End of level tick may be used to start async computations for the next tick.
	 *
	 * <p><b>Not wired.</b> Listening to this event throws; see
	 * {@link #START_LEVEL_TICK}.
	 */
	public static final Event<EndLevelTick> END_LEVEL_TICK = EventFactory.createArrayBacked(EndLevelTick.class,
			listeners -> level -> {
				for (EndLevelTick listener : listeners) {
					listener.onEndTick(level);
				}
			});

	@FunctionalInterface
	public interface StartTick {
		void onStartTick(Minecraft client);
	}

	@FunctionalInterface
	public interface EndTick {
		void onEndTick(Minecraft client);
	}

	@FunctionalInterface
	public interface StartLevelTick {
		void onStartTick(ClientLevel level);
	}

	@FunctionalInterface
	public interface EndLevelTick {
		void onEndTick(ClientLevel level);
	}
}
