package net.fabricmc.fabric.api.networking.v1;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for the lifecycle of a server-side <b>configuration</b> connection.
 *
 * <p>All three constants are <b>wired</b> as of 2026-10-24, from a method hook in
 * {@code net.fabricmc.fabric.mixin.networking.configuration.ServerConfigurationConnectionMixin}. Until
 * then they were refused, and the refused text is preserved in that class's comment along with why it
 * was not decisive.
 *
 * <p>{@code BEFORE_CONFIGURE} and {@code CONFIGURE} have no host <i>event</i> counterpart: NeoForge's
 * configuration tasks are collected by a <b>mod-bus</b> event, {@code RegisterConfigurationTasksEvent},
 * and two facts about it were measured with {@code javap -p -c} of the deployed
 * {@code ServerConfigurationPacketListenerImpl} rather than assumed:
 *
 * <ul>
 *   <li>it <b>IS</b> per connection. The class constructs one with
 *       {@code ServerConfigurationPacketListener} — the per-connection listener — and posts it with
 *       {@code ModLoader.postEventWithReturn}, then reads back
 *       {@code getConfigurationTasks()} in the same method;</li>
 *   <li>and it is dispatched on FML's <b>mod event bus</b>, for which this platform has <b>no
 *       facility</b>: every native module binds on {@code NeoForge.EVENT_BUS}, and
 *       {@code IModBusEvent} and {@code ModLoader.} occur <b>zero</b> times under
 *       {@code platform/neoforge/src}.</li>
 * </ul>
 *
 * <p><b>Neither fact makes the events unreachable, and this comment used to conclude that it did.</b>
 * A method hook does not need the mod bus: the mixin above fires the pair from
 * {@code startConfiguration} HEAD and {@code runConfiguration} HEAD. The second anchor is the one that
 * had to be measured rather than guessed — {@code startConfiguration} does not call
 * {@code runConfiguration}, {@code handlePong} does, after the peer's channel list is settled, so
 * {@code runConfiguration} HEAD is the first moment {@code ServerConfigurationNetworking.canSend()}
 * can answer correctly.
 *
 * <p>{@code DISCONNECT} fires upstream when a configuration-phase connection ends. NeoForge has no
 * such event; the nearest is {@code PlayerEvent.PlayerLoggedOutEvent}, which never runs for a
 * connection that disconnects <i>during</i> configuration — precisely the case upstream's constant
 * exists for, and precisely why it is hooked at {@code onDisconnect} HEAD instead.
 */
public final class ServerConfigurationConnectionEvents {

	/*
	 * WIRED 2026-10-24. All three constants used to be NetworkingUnwiredEvent.create(...) with the
	 * reason "this platform has no mod-event-bus facility" - a reason about FML's MOD bus
	 * (RegisterConfigurationTasksEvent is an IModBusEvent), not about reachability. The host has the
	 * methods, and method hooks do not need the mod bus. That is the same correction as
	 * fabric-entity-events-v1's refusals, and the reason text is kept below rather than deleted so the
	 * next reader can see what was measured then and why it was not decisive.
	 *
	 * Original reason, preserved verbatim:
	 *   "This platform has no mod-event-bus facility. NeoForge's only configuration registration hook,
	 *    RegisterConfigurationTasksEvent, IS per connection - measured with javap -p -c of the deployed
	 *    ServerConfigurationPacketListenerImpl: it is constructed with the
	 *    ServerConfigurationPacketListener and posted with ModLoader.postEventWithReturn. But it is
	 *    dispatched on FML's mod event bus, and every native module here binds on NeoForge.EVENT_BUS."
	 *
	 * The anchors, and why CONFIGURE is the delicate one: see
	 * net.fabricmc.fabric.mixin.networking.configuration.ServerConfigurationConnectionMixin. Briefly -
	 * startConfiguration does NOT call runConfiguration; handlePong does, after the peer's channel list
	 * is settled, so runConfiguration HEAD is the first moment ServerConfigurationNetworking.canSend()
	 * can answer correctly. Firing CONFIGURE at startConfiguration HEAD would silently answer false and
	 * a mod's task would never be queued.
	 */

	public static final Event<Configure> BEFORE_CONFIGURE = EventFactory.createArrayBacked(Configure.class,
			callbacks -> (handler, server) -> {
				for (Configure callback : callbacks) {
					callback.onSendConfiguration(handler, server);
				}
			});

	public static final Event<Configure> CONFIGURE = EventFactory.createArrayBacked(Configure.class,
			callbacks -> (handler, server) -> {
				for (Configure callback : callbacks) {
					callback.onSendConfiguration(handler, server);
				}
			});

	public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(Disconnect.class,
			callbacks -> (handler, server) -> {
				for (Disconnect callback : callbacks) {
					callback.onConfigureDisconnect(handler, server);
				}
			});

	private ServerConfigurationConnectionEvents() {
	}

	@FunctionalInterface
	public interface Configure {
		void onSendConfiguration(ServerConfigurationPacketListenerImpl handler, MinecraftServer server);
	}

	@FunctionalInterface
	public interface Disconnect {
		void onConfigureDisconnect(ServerConfigurationPacketListenerImpl handler, MinecraftServer server);
	}
}
