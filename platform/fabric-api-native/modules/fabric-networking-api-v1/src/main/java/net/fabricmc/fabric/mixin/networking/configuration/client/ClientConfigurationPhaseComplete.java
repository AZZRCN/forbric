package net.fabricmc.fabric.mixin.networking.configuration.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;

import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fires {@link ClientConfigurationConnectionEvents#COMPLETE} and then
 * {@link ClientConfigurationConnectionEvents#READY}.
 *
 * <h2>Upstream's own anchor, instruction for instruction (measured 2026-10-25)</h2>
 * Upstream injects {@code handleConfigurationFinished} at
 * {@code @At(value = "NEW", target = "(Lnet/minecraft/client/Minecraft;Lnet/minecraft/network/Connection;Lnet/minecraft/client/multiplayer/CommonListenerCookie;)Lnet/minecraft/client/multiplayer/ClientPacketListener;")}
 * (its own annotation, read with {@code javap -p -v}) and calls its addon's {@code handleComplete}, whose
 * body invokes COMPLETE and then READY and then clears the addon. The deployed
 * {@code ClientConfigurationPacketListenerImpl.handleConfigurationFinished} was disassembled with
 * {@code javap -p -c}: offset 72 is the only {@code new ClientPacketListener} in the method, reached after
 * the registry freeze at 22-51 and the protocol bind at 52-67. So the class-name form of the target used
 * here names exactly that instruction, and the ORDER is kept because it is upstream's: COMPLETE, then
 * READY, from one hook.
 *
 * <p>Why NEW and not RETURN: at this point the play listener does not exist yet, which is what upstream
 * means by "the configuration phase is complete, the play phase has not started" - a listener that looks
 * at {@code Minecraft.getConnection()} here must see null, and it does. Injecting at RETURN would also
 * fire after {@code Connection.setupInboundProtocol} had already replaced the listener, i.e. after the
 * play phase had begun.
 */
@Mixin(ClientConfigurationPacketListenerImpl.class)
public abstract class ClientConfigurationPhaseComplete {

	@Inject(method = "handleConfigurationFinished(Lnet/minecraft/network/protocol/configuration/ClientboundFinishConfigurationPacket;)V",
			at = @At(value = "NEW", target = "Lnet/minecraft/client/multiplayer/ClientPacketListener;"))
	private void forbric$fireCompleteAndReady(ClientboundFinishConfigurationPacket packet, CallbackInfo ci) {
		ClientConfigurationPacketListenerImpl self = (ClientConfigurationPacketListenerImpl) (Object) this;
		Minecraft client = Minecraft.getInstance();

		NetworkingProbe.fired("ClientConfigurationConnectionEvents.COMPLETE");
		ClientConfigurationConnectionEvents.COMPLETE.invoker().onConfigurationComplete(self, client);

		NetworkingProbe.fired("ClientConfigurationConnectionEvents.READY");
		ClientConfigurationConnectionEvents.READY.invoker().onConfigurationReady(self, client);
	}
}
