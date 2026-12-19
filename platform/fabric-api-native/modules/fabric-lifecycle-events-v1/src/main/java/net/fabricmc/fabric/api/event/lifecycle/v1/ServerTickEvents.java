package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Contains events that are triggered on the server every tick.
 *
 * <p>A dedicated server may "pause" if no player is present for a certain length of time (by
 * default, 1 minute). See {@code pause-when-empty-seconds} in {@code server.properties}. When
 * the server is "paused", none of the events here will be invoked.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #START_SERVER_TICK}</td><td>{@code ServerTickEvent.Pre}</td>
 *       <td>{@code MinecraftServer.tickServer:991}</td><td>see below</td></tr>
 *   <tr><td>{@link #END_SERVER_TICK}</td><td>{@code ServerTickEvent.Post}</td>
 *       <td>{@code MinecraftServer.tickServer:1015}</td><td><b>yes</b></td></tr>
 *   <tr><td>{@link #START_LEVEL_TICK}</td><td>{@code LevelTickEvent.Pre}</td>
 *       <td>{@code MinecraftServer.tickChildren:1137}</td><td><b>no</b> - see below</td></tr>
 *   <tr><td>{@link #END_LEVEL_TICK}</td><td>{@code LevelTickEvent.Post}</td>
 *       <td>{@code MinecraftServer.tickChildren:1146}</td><td><b>yes</b></td></tr>
 * </table>
 *
 * <h2>{@link #START_SERVER_TICK}: one counter increment apart</h2>
 * Upstream fires at
 * {@code @At("INVOKE", target = "MinecraftServer;tickChildren(Ljava/util/function/BooleanSupplier;)V")}
 * in {@code tickServer}, i.e. after {@code this.tickCount++} (line 990) and after
 * {@code fireServerTickPre} (line 991) is <b>not</b> where it fires — NeoForge's post <i>is</i>
 * line 991. Both are after the increment, so {@code server.getTickCount()} is identical at both
 * firing points. The only difference is that on NeoForge the event bus runs
 * {@code tickRateManager.tick()} (line 992) afterwards while upstream runs it before. Nothing a
 * listener can read differs.
 *
 * <h2>{@link #START_LEVEL_TICK} fires earlier than upstream, and this one is real</h2>
 * Upstream fires at
 * {@code @At(value = "FIELD", target = "ServerLevel;handlingTick:Z", opcode = PUTFIELD, ordinal = 0, shift = AFTER)}
 * in {@code ServerLevel.tick} — deliberately, so that {@code level.isHandlingTick()} is already
 * {@code true} when the listener runs (upstream says so in a comment). NeoForge posts
 * {@code LevelTickEvent.Pre} from {@code MinecraftServer.tickChildren:1137}, which is
 * <b>immediately before {@code level.tick(haveTime)}</b> (line 1140) and therefore before
 * {@code this.handlingTick = true} (line 367).
 *
 * <p>Consequence: a listener that calls {@link ServerLevel#isHandlingTick()} gets {@code false}
 * on Forbric where it got {@code true} on Fabric. It is reported at runtime when this event is
 * first wired. It is <b>not</b> an unwired event, because the tick boundary itself — the thing
 * the event is named for — is in the right place; only one derived query differs.
 */
public final class ServerTickEvents {
	private ServerTickEvents() {
	}

	/**
	 * Called at the start of the server tick.
	 *
	 * <p>When the dedicated server is "paused", this event is not invoked.
	 */
	public static final Event<StartTick> START_SERVER_TICK = EventFactory.createArrayBacked(StartTick.class, callbacks -> server -> {
		for (StartTick event : callbacks) {
			event.onStartTick(server);
		}
	});

	/**
	 * Called at the end of the server tick.
	 *
	 * <p>When the dedicated server is "paused", this event is not invoked.
	 */
	public static final Event<EndTick> END_SERVER_TICK = EventFactory.createArrayBacked(EndTick.class, callbacks -> server -> {
		for (EndTick event : callbacks) {
			event.onEndTick(server);
		}
	});

	/**
	 * Called at the start of a ServerLevel's tick.
	 *
	 * <p>When the dedicated server is "paused", this event is not invoked.
	 *
	 * <p>See the class Javadoc: on Forbric this fires before {@code handlingTick} is set, whereas
	 * upstream fires after.
	 */
	public static final Event<StartLevelTick> START_LEVEL_TICK = EventFactory.createArrayBacked(StartLevelTick.class, callbacks -> level -> {
		for (StartLevelTick callback : callbacks) {
			callback.onStartTick(level);
		}
	});

	/**
	 * Called at the end of a ServerLevel's tick.
	 *
	 * <p>End of level tick may be used to start async computations for the next tick.
	 *
	 * <p>When the dedicated server is "paused", this event is not invoked.
	 */
	public static final Event<EndLevelTick> END_LEVEL_TICK = EventFactory.createArrayBacked(EndLevelTick.class, callbacks -> level -> {
		for (EndLevelTick callback : callbacks) {
			callback.onEndTick(level);
		}
	});

	@FunctionalInterface
	public interface StartTick {
		void onStartTick(MinecraftServer server);
	}

	@FunctionalInterface
	public interface EndTick {
		void onEndTick(MinecraftServer server);
	}

	@FunctionalInterface
	public interface StartLevelTick {
		void onStartTick(ServerLevel level);
	}

	@FunctionalInterface
	public interface EndLevelTick {
		void onEndTick(ServerLevel level);
	}
}
