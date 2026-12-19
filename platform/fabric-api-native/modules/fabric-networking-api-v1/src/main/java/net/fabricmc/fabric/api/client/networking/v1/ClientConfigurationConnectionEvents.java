package net.fabricmc.fabric.api.client.networking.v1;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for the lifecycle of a client-side <b>configuration</b> connection.
 *
 * <h2>Forbric: which of the five fire, and from where (measured 2026-10-25)</h2>
 * <p>{@link #INIT} is a real event. It fires from this module's
 * {@code ClientConfigurationListenerTracker} at the RETURN of
 * {@code ClientConfigurationPacketListenerImpl}'s constructor, which is upstream's own occasion
 * ({@code ClientConfigurationNetworkAddon.invokeInitEvent} is called from the addon's {@code lateInit},
 * driven by that same constructor). It needs no host event: the listener class is a plain client class
 * in the deployed jar, so the notification is a method hook.
 *
 * <p>{@link #START} is a real event. Upstream fires it from its client configuration addon's
 * {@code invokeStartEvent}, guarded by a per-connection {@code hasStarted} flag, either when the server
 * announces its channel list ({@code receiveRegistration}) or when the server reports itself ready
 * ({@code onServerReady}). Neither is a host event - it is the configuration-phase registration exchange,
 * which the host runs itself - so this module fires it at the same occasion from the first
 * configuration-phase {@code ClientboundCustomPayloadPacket} the client receives, at the HEAD of
 * {@code ClientConfigurationPacketListenerImpl.handleCustomPayload(ClientboundCustomPayloadPacket)}, once
 * per connection. Measured with {@code javap -p -c} on the deployed jar: that method is where
 * {@code MinecraftRegisterPayload} (the channel announcement), {@code ModdedNetworkQueryPayload /}
 * {@code ModdedNetworkPayload} (the host's own equivalent) and {@code BrandPayload} are all dispatched,
 * so it is the packet that carries the announcement START exists for. One named divergence is reported
 * once at runtime: this fires BEFORE that first payload is handled, where upstream fires it as the
 * registration is applied, so a listener that calls {@code ClientConfigurationNetworking.canSend(...)}
 * from inside START can see the peer's channels not yet recorded.
 *
 * <p>{@link #COMPLETE} and {@link #READY} are real events, and they are <b>upstream's own anchor</b>
 * rather than an equivalent one: its {@code ClientConfigurationPacketListenerImplMixin} injects
 * {@code handleConfigurationFinished} at {@code @At(value = "NEW", target = ...ClientPacketListener)}, and
 * its addon's {@code handleComplete} invokes COMPLETE and then READY. Both are measured on this host with
 * {@code javap -p -c}: {@code handleConfigurationFinished} contains exactly one
 * {@code new ClientPacketListener}, at offset 72, after the registry freeze and before
 * {@code Connection.setupInboundProtocol}. This module fires the pair from that instruction, in that
 * order, from {@code ClientConfigurationPhaseComplete}.
 *
 * <p>{@link #DISCONNECT} is a real event as of 2026-10-26, and the measurement that kept it refused
 * until then is also the reason the anchor is right: upstream fires it from
 * {@code ClientConfigurationNetworkAddon.invokeDisconnectEvent}, which its
 * {@code ClientCommonPacketListenerImplMixin} calls from {@code ClientCommonPacketListenerImpl#onDisconnect}.
 * In the deployed source the ONLY call site of {@code onDisconnect} is
 * {@code Connection#handleDisconnection} (reached from {@code Connection#tick} once the connection is
 * no longer open), and a SUCCESSFUL configuration phase never reaches it -
 * {@code handleConfigurationFinished} builds the play listener with
 * {@code new ClientPacketListener(...)} and hands the connection over without disconnecting the
 * configuration one. So the event fires exactly when a client is disconnected DURING configuration,
 * and this module's {@code ClientConfigurationListenerTracker} mixin is already at that
 * {@code onDisconnect} (it forgets the client configuration listener there). The constant moved from
 * {@code NetworkingUnwiredEvent.create(...)} to a real array-backed event fired from there.
 *
 * <p>The drive is measured, not assumed: {@code probe/clientcheck}'s
 * {@code ConnectionDisconnectDrive} opens a second real connection to the integrated server, lets its
 * login <b>complete</b> (it receives {@code ClientboundLoginFinishedPacket}, acknowledges it, and the
 * server answers with the first configuration-phase payload), and closes the connection at the HEAD of
 * that first configuration payload. The client's configuration listener then runs its own
 * {@code onDisconnect}. That run asserts the event fired exactly once for that connection while the
 * run's ordinary configuration (which completed and joined the world) never fired it.
 */
public final class ClientConfigurationConnectionEvents {

	public static final Event<Init> INIT = EventFactory.createArrayBacked(Init.class, callbacks -> (handler, client) -> {
		for (Init callback : callbacks) {
			callback.onConfigurationInit(handler, client);
		}
	});

	public static final Event<Start> START = EventFactory.createArrayBacked(Start.class, callbacks -> (handler, client) -> {
		for (Start callback : callbacks) {
			callback.onConfigurationStart(handler, client);
		}
	});

	public static final Event<Complete> COMPLETE = EventFactory.createArrayBacked(Complete.class, callbacks -> (handler, client) -> {
		for (Complete callback : callbacks) {
			callback.onConfigurationComplete(handler, client);
		}
	});

	/**
	 * Fired once for a client-side configuration connection that ends <i>during</i> configuration,
	 * from the configuration listener's own {@code onDisconnect}.
	 */
	public static final Event<Disconnect> DISCONNECT = EventFactory.createArrayBacked(Disconnect.class,
			callbacks -> (handler, client) -> {
				for (Disconnect callback : callbacks) {
					callback.onConfigurationDisconnect(handler, client);
				}
			});

	public static final Event<Ready> READY = EventFactory.createArrayBacked(Ready.class, callbacks -> (handler, client) -> {
		for (Ready callback : callbacks) {
			callback.onConfigurationReady(handler, client);
		}
	});

	private ClientConfigurationConnectionEvents() {
	}

	@FunctionalInterface
	public interface Init {
		void onConfigurationInit(ClientConfigurationPacketListenerImpl handler, Minecraft client);
	}

	@FunctionalInterface
	public interface Start {
		void onConfigurationStart(ClientConfigurationPacketListenerImpl handler, Minecraft client);
	}

	@FunctionalInterface
	public interface Complete {
		void onConfigurationComplete(ClientConfigurationPacketListenerImpl handler, Minecraft client);
	}

	@FunctionalInterface
	public interface Disconnect {
		void onConfigurationDisconnect(ClientConfigurationPacketListenerImpl handler, Minecraft client);
	}

	@FunctionalInterface
	public interface Ready {
		void onConfigurationReady(ClientConfigurationPacketListenerImpl handler, Minecraft client);
	}
}
