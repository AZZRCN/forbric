package net.fabricmc.fabric.impl.networking;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

import net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;

/**
 * Wires this module's server-side events onto the real NeoForge event bus.
 *
 * <h2>Rules, inherited from the modules before this one</h2>
 * <ol>
 *   <li><b>The event class is always passed explicitly</b> to {@code addListener}, because the
 *       one-argument overload derives the event type from the lambda's generic signature and
 *       {@code javac} may infer {@code T = Event}, registering the listener for the wrong type.</li>
 *   <li><b>The probe is told before the dispatch</b>, so a listener that throws cannot make the
 *       event look like it never arrived.</li>
 *   <li><b>Nothing is swallowed.</b> A listener exception propagates into the host's bus exactly as
 *       it would on Fabric.</li>
 *   <li><b>Divergences are reported once, when the event fires</b> — not at install time, because a
 *       divergence that never becomes observable during a run is not evidence of anything.</li>
 * </ol>
 */
public final class NetworkingBindings {

	private NetworkingBindings() {
	}

	static void installServer() {
		// The running server, for the configuration phase where no player exists yet.
		NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, event -> HostState.server(event.getServer()));

		bindStartTracking();
		bindStopTracking();
		bindJoin();
		bindDisconnect();
	}

	private static void bindStartTracking() {
		NetworkingProbe.declareWired("EntityTrackingEvents.START_TRACKING");
		NeoForge.EVENT_BUS.addListener(PlayerEvent.StartTracking.class, event -> {
			NetworkingProbe.fired("EntityTrackingEvents.START_TRACKING");
			NetworkingProbe.reportOnce("EntityTrackingEvents.START_TRACKING",
					"fires from NeoForge's PlayerEvent.StartTracking, posted when the ChunkMap's tracked-entity"
							+ " update decides to start sending an entity to a player. Upstream injects at the head"
							+ " of the same decision inside its ServerEntityMixin. The arguments are the same pair in"
							+ " the same order (tracked entity, tracking player). The divergence is that NeoForge"
							+ " posts this from PlayerList/ChunkMap after the tracker has recorded the pairing,"
							+ " whereas upstream injects at the point the tracker adds the player, so a listener that"
							+ " asks the entity whether that player is already tracking it gets a different answer.");

			EntityTrackingEvents.START_TRACKING.invoker()
					.onStartTracking(event.getTarget(), (ServerPlayer) event.getEntity());
		});
	}

	private static void bindStopTracking() {
		NetworkingProbe.declareWired("EntityTrackingEvents.STOP_TRACKING");
		NeoForge.EVENT_BUS.addListener(PlayerEvent.StopTracking.class, event -> {
			NetworkingProbe.fired("EntityTrackingEvents.STOP_TRACKING");
			NetworkingProbe.reportOnce("EntityTrackingEvents.STOP_TRACKING",
					"fires from NeoForge's PlayerEvent.StopTracking, posted when the tracker removes a player from"
							+ " an entity's tracked set. Upstream injects at the head of the same removal inside its"
							+ " ServerEntityMixin; as with START_TRACKING the arguments match exactly and the"
							+ " divergence is that the host has already updated its own tracker bookkeeping.");

			EntityTrackingEvents.STOP_TRACKING.invoker()
					.onStopTracking(event.getTarget(), (ServerPlayer) event.getEntity());
		});
	}

	private static void bindJoin() {
		NetworkingProbe.declareWired("ServerPlayConnectionEvents.JOIN");
		NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerLoggedInEvent.class, event -> {
			NetworkingProbe.fired("ServerPlayConnectionEvents.JOIN");
			NetworkingProbe.reportOnce("ServerPlayConnectionEvents.JOIN",
					"fires from NeoForge's PlayerEvent.PlayerLoggedInEvent, posted at the end of"
							+ " PlayerList.placeNewPlayer. Upstream fires JOIN from its ServerPlayNetworkAddon when"
							+ " the client's channel registration completes, which is earlier in the same sequence"
							+ " and is why upstream hands over the addon's own PacketSender. The PacketSender here"
							+ " is reconstructed over the player's live connection, so it sends on the same path;"
							+ " the difference a listener can observe is that the client's channel list has already"
							+ " been negotiated by this point, whereas upstream's JOIN is what completes it.");

			if (!(event.getEntity() instanceof ServerPlayer player)) {
				return;
			}

			ServerGamePacketListenerImpl handler = player.connection;
			PacketSender sender = new PacketSenderImpl(handler.getConnection(), true);
			ServerPlayConnectionEvents.JOIN.invoker()
					.onPlayReady(handler, sender, player.level().getServer());
		});
	}

	private static void bindDisconnect() {
		NetworkingProbe.declareWired("ServerPlayConnectionEvents.DISCONNECT");
		NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerLoggedOutEvent.class, event -> {
			NetworkingProbe.fired("ServerPlayConnectionEvents.DISCONNECT");
			NetworkingProbe.reportOnce("ServerPlayConnectionEvents.DISCONNECT",
					"fires from NeoForge's PlayerEvent.PlayerLoggedOutEvent, posted when PlayerList removes the"
							+ " player. Upstream fires DISCONNECT from ServerGamePacketListenerImplMixin when the"
							+ " network handler is removed, which also runs for a connection that never reached the"
							+ " play phase. Here the event implies a player existed, so a connection that dropped"
							+ " before joining reaches no listener: that is a strict subset, and it is reported"
							+ " rather than hidden.");

			if (!(event.getEntity() instanceof ServerPlayer player)) {
				return;
			}

			ServerGamePacketListenerImpl handler = player.connection;
			ServerPlayConnectionEvents.DISCONNECT.invoker().onPlayDisconnect(handler, player.level().getServer());
		});
	}
}
