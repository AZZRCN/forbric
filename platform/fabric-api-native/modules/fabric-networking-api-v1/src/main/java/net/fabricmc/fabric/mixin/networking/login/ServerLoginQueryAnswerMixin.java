package net.fabricmc.fabric.mixin.networking.login;

import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.impl.networking.login.ServerLoginQueryAddon;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Routes a login query answer to this module's receiver, and leaves every other answer to the
 * host's own refusal.
 *
 * <h2>Why this is an injection and not a redirect</h2>
 * The host's whole method is a refusal:
 * {@code ServerLoginPacketListenerImpl.handleCustomQueryPacket(ServerboundCustomQueryAnswerPacket)}
 * disassembles to {@code aload_0 / getstatic DISCONNECT_UNEXPECTED_QUERY / invokevirtual
 * disconnect(Component) / return} on {@code minecraft-patched-26.2.0.88.jar} (measured
 * 2026-10-26 with {@code javap -p -c}). There is nothing to redirect and nothing to wrap: the
 * only way to give a legitimate answer a path is to take the method over for the answers this
 * module recognises, which is what upstream's {@code ServerLoginPacketListenerImplMixin} does at
 * the same HEAD.
 *
 * <h2>The negative case is the default branch, by construction</h2>
 * {@code ci.cancel()} is called <b>only</b> when {@link ServerLoginQueryAddon#handleAnswer}
 * returns true, and that method returns false for an unknown transaction id, for a channel with
 * no receiver, and for a payload this module did not create. In every one of those cases control
 * returns into the host's own body and the disconnect runs exactly as it did before this mixin
 * existed. There is no branch that consumes a packet without reporting it: the miss is logged by
 * {@code handleAnswer}, and the host's disconnect is the observable result.
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public class ServerLoginQueryAnswerMixin {

	@Inject(method = "handleCustomQueryPacket", at = @At("HEAD"), cancellable = true)
	private void forbric$handleQueryAnswer(ServerboundCustomQueryAnswerPacket packet, CallbackInfo ci) {
		ServerLoginQueryAddon addon = ServerLoginQueryAddon
				.get((ServerLoginPacketListenerImpl) (Object) this);

		if (addon != null && addon.handleAnswer(packet)) {
			ci.cancel();
		}
	}
}
