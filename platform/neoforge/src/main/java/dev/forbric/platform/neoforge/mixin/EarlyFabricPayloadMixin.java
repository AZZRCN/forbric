package dev.forbric.platform.neoforge.mixin;

import net.minecraft.network.protocol.common.ClientCommonPacketListener;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.configuration.ClientConfigurationPacketListener;

import net.neoforged.neoforge.client.network.registration.ClientNetworkRegistry;
import net.neoforged.neoforge.network.registration.ChannelAttributes;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Classifies a non-NeoForge peer as "other" when its FIRST modded payload arrives before NeoForge has
 * done so, instead of disconnecting.
 *
 * <h2>The measured failure this repairs</h2>
 * A real Fabric server sends {@code fabric:registry/sync} as a configuration-phase payload. On a
 * Forbric client the payload arrives before NeoForge's {@code No Payload Setup} state has been
 * cleared, so the host's own handler in
 * {@code ClientNetworkRegistry.handleModdedPayload} takes its early null branch and disconnects:
 *
 * <pre>
 * [Netty NIO IO #0/WARN] [net.neoforged.neoforge.client.network.registration.ClientNetworkRegistry/]:
 *   Received a modded payload before channel negotiation; disconnecting.
 * [Render thread/WARN] [..ClientCommonPacketListenerImpl/]:
 *   Client disconnected with reason: Incompatible client! Please use NeoForge 26.2.0.88 (No Payload Setup)
 * </pre>
 *
 * <p>Measured 2026-11-23 on the crossed pair (a real Fabric server with a modded BLOCK registry and a
 * Forbric client carrying one extra content mod). It does <b>not</b> happen when the two registries are
 * identical, because then the Fabric server has nothing to send during configuration and the first
 * modded payload arrives in play, after {@code handleConfigurationFinished} has run
 * {@code initializeOtherConnection}.
 *
 * <h2>Why this is the host's own "other server" path, not a bypass</h2>
 * NeoForge already contains the correct handling for a peer that is not running NeoForge:
 * {@code ClientNetworkRegistry.initializeOtherConnection(ClientConfigurationPacketListener)} installs
 * the empty payload setup, the {@code OTHER} connection type, the compatibility filters and the
 * client's listening-channel registration. The client normally reaches it from
 * {@code handleEnabledFeatures} or at {@code handleConfigurationFinished}; this hook reaches it at the
 * first moment that actually needs the answer - the first modded payload - by calling that same public
 * method. It names no mod, no channel and no payload: the trigger is "the host's channel set for this
 * connection was never initialized, and a configuration-phase listener is available".
 *
 * <p>After the call, the host's own negotiator still decides whether any local component is mandatory:
 * if the Forbric client carries a payload that requires NeoForge, {@code configureOtherConnection}
 * disconnects with NeoForge's own "you are trying to connect to a server that is not running NeoForge"
 * message. Nothing is forced.
 */
@Mixin(ClientNetworkRegistry.class)
public abstract class EarlyFabricPayloadMixin {

	@Inject(method = "handleModdedPayload", at = @At("HEAD"))
	private static void forbric$classifyOtherPeerBeforePayload(
			ClientCommonPacketListener listener,
			ClientboundCustomPayloadPacket packet,
			CallbackInfo ci) {
		if (ChannelAttributes.getPayloadSetup(listener.getConnection()) != null) {
			return;
		}

		if (listener instanceof ClientConfigurationPacketListener configuration) {
			ClientNetworkRegistry.initializeOtherConnection(configuration);
		}
	}
}
