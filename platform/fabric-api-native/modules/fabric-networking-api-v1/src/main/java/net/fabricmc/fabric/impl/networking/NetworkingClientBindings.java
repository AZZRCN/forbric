package net.fabricmc.fabric.impl.networking;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;

import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.PacketSender;

/**
 * The client half of the wiring. Loaded only when {@code net.minecraft.client.Minecraft} resolves,
 * so a dedicated server never touches it.
 *
 * <p><b>Not exercised by this project's acceptance harness</b>, which runs a dedicated server. The
 * firing points are established from the deployed NeoForge sources and the ledger records them as
 * wired; the evidence report says plainly that they have not been observed.
 */
final class NetworkingClientBindings {

	private NetworkingClientBindings() {
	}

	static void install() {
		// The client half of the ledger is declared by loading that class, not by naming its
		// constants here: see NetworkingClientProbe for the measured NoClassDefFoundError that
		// makes the split necessary rather than stylistic.
		NetworkingClientProbe.touch();
		bindJoin();
		bindDisconnect();
	}

	private static void bindJoin() {
		NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingIn.class, event -> {
			NetworkingProbe.fired("ClientPlayConnectionEvents.JOIN");
			NetworkingProbe.reportOnce("ClientPlayConnectionEvents.JOIN",
					"fires from NeoForge's ClientPlayerNetworkEvent.LoggingIn, posted when the client's player is"
							+ " added to a level. Upstream fires JOIN when its client network addon finishes the"
							+ " channel registration handshake. Both are the moment the play channel becomes usable,"
							+ " but the PacketSender here is reconstructed over the connection rather than being the"
							+ " addon's own, and the channel list has already been negotiated by this point.");

			Minecraft client = Minecraft.getInstance();
			ClientPacketListener handler = client.getConnection();

			if (handler == null) {
				return;
			}

			PacketSender sender = new PacketSenderImpl(handler.getConnection(), false);
			ClientPlayConnectionEvents.JOIN.invoker().onPlayReady(handler, sender, client);
			ClientSideDispatch.flushPendingPlay();
		});
	}

	private static void bindDisconnect() {
		NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class, event -> {
			NetworkingProbe.fired("ClientPlayConnectionEvents.DISCONNECT");
			NetworkingProbe.reportOnce("ClientPlayConnectionEvents.DISCONNECT",
					"fires from NeoForge's ClientPlayerNetworkEvent.LoggingOut, posted when the client leaves a"
							+ " level. Upstream fires DISCONNECT from its client play network addon when the play"
							+ " channel is torn down. NeoForge also posts LoggingOut on a dimension change, where"
							+ " upstream would not fire DISCONNECT, so this is a strict superset: a listener that"
							+ " tears state down on DISCONNECT runs once more than it would on Fabric.");

			Minecraft client = Minecraft.getInstance();
			ClientPacketListener handler = event.getConnection() == null ? null : client.getConnection();

			if (handler == null) {
				return;
			}

			ClientSideDispatch.clearPendingPlay();
			ClientPlayConnectionEvents.DISCONNECT.invoker().onPlayDisconnect(handler, client);
		});
	}
}
