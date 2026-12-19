package net.fabricmc.fabric.mixin.networking.login.client;

import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;

import net.fabricmc.fabric.impl.networking.login.ClientLoginQueryAddon;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Answers a login query on the client, before the host's own unconditional "not understood"
 * answer.
 *
 * <h2>The anchor is upstream's</h2>
 * Not {@code HEAD}: the host's first instruction updates the connecting screen to
 * "connect.negotiating", and upstream — whose
 * {@code ClientHandshakePacketListenerImplMixin.handleQueryRequest} is this same injector —
 * deliberately lets that run first and injects immediately <b>after</b> the
 * {@code Consumer.accept} call. Injecting at HEAD would work but would silently skip that status
 * update for every query, which is a divergence nobody asked for.
 *
 * <p>Measured 2026-10-26 with {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar}:
 * {@code handleCustomQuery} begins with exactly one
 * {@code InterfaceMethod java/util/function/Consumer.accept:(Ljava/lang/Object;)V} (offset 10),
 * then sends the host's null answer. Cancelling after that call therefore replaces <i>only</i>
 * the null answer, which is what a receiver's own answer must replace.
 *
 * <h2>When it does not cancel</h2>
 * When the addon declines — no receiver for the channel, or a payload this module did not create
 * — the host's body continues and sends its null answer, the protocol's "not understood". That is
 * not a silent drop: the server's handler receives {@code understood=false} and an empty buffer,
 * which is exactly the case {@code ServerLoginNetworking.LoginQueryResponseHandler} documents.
 */
@Mixin(ClientHandshakePacketListenerImpl.class)
public class ClientLoginQueryMixin {

	@Inject(method = "handleCustomQuery", at = @At(value = "INVOKE",
			target = "Ljava/util/function/Consumer;accept(Ljava/lang/Object;)V", shift = At.Shift.AFTER),
			cancellable = true)
	private void forbric$answerQuery(ClientboundCustomQueryPacket packet, CallbackInfo ci) {
		ClientLoginQueryAddon addon = ClientLoginQueryAddon
				.get((ClientHandshakePacketListenerImpl) (Object) this);

		if (addon != null && addon.handleQuery(packet)) {
			ci.cancel();
		}
	}
}
