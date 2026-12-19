package net.fabricmc.fabric.impl.networking;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import net.neoforged.neoforge.network.handling.IPayloadContext;

import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.impl.networking.context.PacketContextImpl;

/**
 * Turns a host payload delivery into the Fabric callback for the two serverbound protocols.
 *
 * <h2>What is reconstructed, and why it is not a guess</h2>
 * Fabric synthesises its {@code Context} from state its network addon holds per connection. This
 * module rebuilds the same three answers — server, player, response sender — from the host's own
 * {@link IPayloadContext} and the player it carries, which is the same connection object. The
 * ambient {@code PacketContext} is bound around the call exactly as upstream binds it, so
 * {@code Context.packetContext()} resolves inside a handler and throws outside one.
 */
final class ServerSideDispatch {

	private ServerSideDispatch() {
	}

	static void serverbound(ConnectionProtocol protocol, CustomPacketPayload payload, Object handler,
			IPayloadContext context) {
		if (protocol == ConnectionProtocol.PLAY) {
			dispatchPlay(payload, handler, context);
		} else {
			dispatchConfiguration(payload, handler, context);
		}
	}

	@SuppressWarnings("unchecked")
	private static void dispatchPlay(CustomPacketPayload payload, Object handler, IPayloadContext context) {
		if (!(context.player() instanceof ServerPlayer player)) {
			throw new IllegalStateException("[Forbric] fabric-networking-api-v1: a play payload arrived with no"
					+ " ServerPlayer in its context; the Fabric callback cannot be given the player it requires");
		}

		MinecraftServer server = player.level().getServer() == null ? HostState.server() : player.level().getServer();
		PacketSender sender = new PacketSenderImpl(context.connection(), true);
		ServerPlayNetworking.Context fabricContext = new ServerPlayNetworking.Context() {
			@Override
			public MinecraftServer server() {
				return server;
			}

			@Override
			public ServerPlayer player() {
				return player;
			}

			@Override
			public PacketSender responseSender() {
				return sender;
			}

			@Override
			public String toString() {
				return "ServerPlayNetworking.Context[" + player.getGameProfile().name() + "]";
			}
		};

		PacketContextImpl.runWith(
				PacketContextImpl.create(server, server == null ? null : server.registryAccess(),
						player.getGameProfile(), context.connection()),
				() -> ((ServerPlayNetworking.PlayPayloadHandler<CustomPacketPayload>) handler)
						.receive(payload, fabricContext));
	}

	@SuppressWarnings("unchecked")
	private static void dispatchConfiguration(CustomPacketPayload payload, Object handler, IPayloadContext context) {
		if (!(context.listener() instanceof ServerConfigurationPacketListenerImpl listener)) {
			throw new IllegalStateException("[Forbric] fabric-networking-api-v1: a configuration payload arrived"
					+ " with a listener that is not a ServerConfigurationPacketListenerImpl");
		}

		MinecraftServer server = HostState.server();
		PacketSender sender = new PacketSenderImpl(context.connection(), true);
		ServerConfigurationNetworking.Context fabricContext = new ServerConfigurationNetworking.Context() {
			@Override
			public MinecraftServer server() {
				return server;
			}

			@Override
			public ServerConfigurationPacketListenerImpl packetListener() {
				return listener;
			}

			@Override
			public PacketSender responseSender() {
				return sender;
			}

			@Override
			public String toString() {
				return "ServerConfigurationNetworking.Context";
			}
		};

		PacketContextImpl.runWith(
				PacketContextImpl.create(server, null, null, context.connection()),
				() -> ((ServerConfigurationNetworking.ConfigurationPacketHandler<CustomPacketPayload>) handler)
						.receive(payload, fabricContext));
	}
}
