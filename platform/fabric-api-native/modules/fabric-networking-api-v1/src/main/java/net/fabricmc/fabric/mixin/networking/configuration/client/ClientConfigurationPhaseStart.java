package net.fabricmc.fabric.mixin.networking.configuration.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;

import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fires {@link ClientConfigurationConnectionEvents#START} once per client configuration connection.
 *
 * <h2>Why this anchor (measured 2026-10-25, {@code javap -p -c})</h2>
 * Upstream fires START from its own client configuration addon's {@code invokeStartEvent}, guarded by a
 * per-connection {@code hasStarted} flag, and the invocation comes from either
 * {@code receiveRegistration} (the server announced its channel list) or {@code onServerReady}. Neither
 * is a host event: the configuration-phase registration exchange is run by the host itself, as
 * {@code MinecraftRegisterPayload} / {@code ModdedNetworkQueryPayload} traffic.
 *
 * <p>On this host the first configuration-phase {@code ClientboundCustomPayloadPacket} is that
 * occasion, and the deployed bytecode says so rather than a guess: the body of
 * {@code ClientConfigurationPacketListenerImpl.handleCustomPayload(ClientboundCustomPayloadPacket)}
 * begins with {@code ClientNetworkRegistry.isConnectionInitialized} + {@code instanceof
 * MinecraftRegisterPayload} (the vanilla channel announcement and the client's answer to it), then
 * {@code ModdedNetworkQueryPayload}, {@code ModdedNetworkPayload}, {@code ModdedNetworkSetupFailedPayload}
 * and {@code BrandPayload} - every packet that carries "this is my channel list". HEAD of that method is
 * therefore the moment the announcement arrives, and {@code @Unique forbric$startFired} is the same
 * once-per-connection guard upstream keeps as {@code hasStarted}.
 *
 * <p><b>One named divergence, reported once at runtime:</b> this fires BEFORE the first payload is
 * handled, where upstream fires it as the registration is applied, so a listener that calls
 * {@code ClientConfigurationNetworking.canSend(...)} from inside START can read the peer's channel set
 * before this very packet has been recorded in it. Firing at RETURN instead would close that gap for
 * the registration payload but not for the brand payload, and would report the event after the payload
 * has already changed client state - neither is upstream's moment either. The divergence is named
 * instead of hidden.
 *
 * @see ClientConfigurationPhaseComplete the same phase's COMPLETE and READY, at their own anchor
 */
@Mixin(ClientConfigurationPacketListenerImpl.class)
public abstract class ClientConfigurationPhaseStart {

	/** Upstream's {@code hasStarted}: the announcement arrives more than once, START fires once. */
	@Unique
	private boolean forbric$startFired;

	@Inject(method = "handleCustomPayload(Lnet/minecraft/network/protocol/common/ClientboundCustomPayloadPacket;)V",
			at = @At("HEAD"))
	private void forbric$fireStart(ClientboundCustomPayloadPacket packet, CallbackInfo ci) {
		if (forbric$startFired) {
			return;
		}

		forbric$startFired = true;

		NetworkingProbe.fired("ClientConfigurationConnectionEvents.START");
		NetworkingProbe.reportOnce("ClientConfigurationConnectionEvents.START",
				"fires at the HEAD of the first configuration-phase ClientboundCustomPayloadPacket, i.e. before"
						+ " that payload has been handled. Upstream fires it from its client configuration"
						+ " addon when the server's registration payload is applied (receiveRegistration) or when"
						+ " the server reports ready (onServerReady), i.e. after the channel list it carries is"
						+ " recorded. A listener that calls ClientConfigurationNetworking.canSend(...) from inside"
						+ " START can therefore see the peer's channels not yet announced.");

		ClientConfigurationConnectionEvents.START.invoker().onConfigurationStart(
				(ClientConfigurationPacketListenerImpl) (Object) this, Minecraft.getInstance());
	}
}
