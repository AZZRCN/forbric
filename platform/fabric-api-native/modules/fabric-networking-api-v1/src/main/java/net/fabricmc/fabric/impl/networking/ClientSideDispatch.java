package net.fabricmc.fabric.impl.networking;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import net.neoforged.neoforge.network.handling.IPayloadContext;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.impl.networking.context.PacketContextImpl;

/**
 * The clientbound half of dispatch.
 *
 * <p>Kept in its own class so that a dedicated server never resolves it: {@link NetworkingImpl}
 * reaches it from a switch arm only when a clientbound payload is actually delivered, and only the
 * client's own entrypoint installs a clientbound handler. On a dedicated server, therefore, no
 * client class is loaded by this module — the same discipline the other native modules use.
 *
 * <p>This half is <b>compiled and wired but not exercised by this project's acceptance harness</b>,
 * which runs a dedicated server. That is stated in the module's evidence report.
 */
final class ClientSideDispatch {

	/**
	 * Clientbound PLAY payloads can arrive while the client is still completing configuration on
	 * NeoForge. Fabric's contract says a {@code ClientPlayNetworking} handler runs in play with a
	 * non-null {@link LocalPlayer}; throwing here disconnects a real pack. Queue those payloads and
	 * dispatch them on {@code ClientPlayerNetworkEvent.LoggingIn}. This is state-based, not
	 * mod-specific.
	 */
	private record PendingPlay(CustomPacketPayload payload, Object handler, Connection connection) {}

	private static final Queue<PendingPlay> PENDING_PLAY = new ConcurrentLinkedQueue<>();

	private ClientSideDispatch() {
	}

	static void flushPendingPlay() {
		if (PENDING_PLAY.isEmpty()) {
			return;
		}
		Minecraft client = Minecraft.getInstance();
		LocalPlayer player = client.player;
		if (player == null) {
			return;
		}
		PendingPlay pending;
		while ((pending = PENDING_PLAY.poll()) != null) {
			dispatchPlay(pending.payload(), pending.handler(), pending.connection(), player);
		}
	}

	static void clearPendingPlay() {
		PENDING_PLAY.clear();
	}

	static void clientbound(ConnectionProtocol protocol, CustomPacketPayload payload, Object handler,
			IPayloadContext context) {
		if (protocol == ConnectionProtocol.PLAY) {
			dispatchPlay(payload, handler, context);
		} else {
			dispatchConfiguration(payload, handler, context);
		}
	}

	private static void dispatchPlay(CustomPacketPayload payload, Object handler, IPayloadContext context) {
		LocalPlayer player;
		try {
			if (context.player() instanceof LocalPlayer localPlayer) {
				player = localPlayer;
			} else {
				player = null;
			}
		} catch (RuntimeException notInPlayYet) {
			player = null;
		}

		if (player == null) {
			PENDING_PLAY.add(new PendingPlay(payload, handler, context.connection()));
			NetworkingProbe.reportOnce("deferred-play-payload",
					"a clientbound PLAY payload arrived before a LocalPlayer existed; deferred until"
							+ " ClientPlayerNetworkEvent.LoggingIn, matching Fabric's play-phase contract");
			return;
		}

		dispatchPlay(payload, handler, context.connection(), player);
	}

	@SuppressWarnings("unchecked")
	private static void dispatchPlay(CustomPacketPayload payload, Object handler, Connection connection,
			LocalPlayer player) {
		Minecraft client = Minecraft.getInstance();
		PacketSender sender = new PacketSenderImpl(connection, false);
		ClientPlayNetworking.Context fabricContext = new ClientPlayNetworking.Context() {
			@Override
			public Minecraft client() {
				return client;
			}

			@Override
			public LocalPlayer player() {
				return player;
			}

			@Override
			public PacketSender responseSender() {
				return sender;
			}

			@Override
			public String toString() {
				return "ClientPlayNetworking.Context";
			}
		};

		PacketContextImpl.runWith(
				PacketContextImpl.create(null, client.level == null ? null : client.level.registryAccess(),
						player.getGameProfile(), connection),
				() -> ((ClientPlayNetworking.PlayPayloadHandler<CustomPacketPayload>) handler)
						.receive(payload, fabricContext));
	}

	@SuppressWarnings("unchecked")
	private static void dispatchConfiguration(CustomPacketPayload payload, Object handler, IPayloadContext context) {
		Minecraft client = Minecraft.getInstance();

		if (!(context.listener() instanceof ClientConfigurationPacketListenerImpl listener)) {
			throw new IllegalStateException("[Forbric] fabric-networking-api-v1: a clientbound configuration"
					+ " payload arrived with a listener that is not a ClientConfigurationPacketListenerImpl");
		}

		PacketSender sender = new PacketSenderImpl(context.connection(), false);
		ClientConfigurationNetworking.Context fabricContext = new ClientConfigurationNetworking.Context() {
			@Override
			public Minecraft client() {
				return client;
			}

			@Override
			public ClientConfigurationPacketListenerImpl packetListener() {
				return listener;
			}

			@Override
			public PacketSender responseSender() {
				return sender;
			}

			@Override
			public String toString() {
				return "ClientConfigurationNetworking.Context";
			}
		};

		PacketContextImpl.runWith(
				PacketContextImpl.create(null, null, null, context.connection()),
				() -> ((ClientConfigurationNetworking.ConfigurationPayloadHandler<CustomPacketPayload>) handler)
						.receive(payload, fabricContext));
	}
}
