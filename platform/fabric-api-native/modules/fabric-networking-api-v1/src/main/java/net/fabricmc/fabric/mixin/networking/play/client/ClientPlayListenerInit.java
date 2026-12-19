package net.fabricmc.fabric.mixin.networking.play.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.client.multiplayer.CommonListenerCookie;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fires {@link ClientPlayConnectionEvents#INIT} once per play connection.
 *
 * <p>Wired 2026-10-25. Upstream's occasion is that same constructor: its
 * {@code ClientPlayNetworkAddon.invokeInitEvent} runs from the addon's {@code lateInit}, called at the
 * RETURN of {@code ClientPacketListener#<init>}. Measured with {@code javap -p} on the deployed jar -
 * the only constructor is
 * {@code ClientPacketListener(Minecraft, Connection, CommonListenerCookie)} - and the class is
 * client-only, so no host event is involved.
 *
 * <p>Why this is a separate config from the configuration-phase tracker: the two mixins target
 * different phases, and this config's package says which. A play-phase mixin listed in a config named
 * "...configuration..." is a config nobody can reason about later.
 *
 * <p>The RETURN, not HEAD: at HEAD the connection field of the new listener is not yet assigned by
 * {@code ClientCommonPacketListenerImpl}'s constructor body, and a listener that asks the handler
 * anything about its connection from inside INIT would read a half-built object.
 */
@Mixin(ClientPacketListener.class)
public class ClientPlayListenerInit {

	@Inject(method = "<init>", at = @At("RETURN"))
	private void forbric$firePlayInit(Minecraft client, Connection connection, CommonListenerCookie cookie,
			CallbackInfo ci) {
		// See ClientConfigurationListenerTracker: the ledger count is part of the wiring, not an extra.
		NetworkingProbe.fired("ClientPlayConnectionEvents.INIT");
		ClientPlayConnectionEvents.INIT.invoker()
				.onPlayInit((ClientPacketListener) (Object) this, Minecraft.getInstance());
	}
}
