package net.fabricmc.fabric.mixin.networking.login.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;

import net.fabricmc.fabric.api.client.networking.v1.ClientLoginConnectionEvents;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.login.ClientLoginQueryAddon;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Creates the login-query state for a client login connection and fires
 * {@link ClientLoginConnectionEvents#INIT}.
 *
 * <p>Wired 2026-10-25 at <b>upstream's own anchor</b>, not at an equivalent one. Upstream's
 * {@code ClientHandshakePacketListenerImplMixin} carries
 * {@code @Inject(method = "<init>", at = @At("RETURN"))} and calls its login addon's {@code lateInit}
 * there, which is what invokes this constant; measured with {@code javap -p -v} on
 * {@code fabric-networking-api-v1-6.3.4+2989c6a09e.jar}. The deployed
 * {@code ClientHandshakePacketListenerImpl} declares exactly one constructor - measured with
 * {@code javap -p} on {@code minecraft-patched-26.2.0.88.jar}:
 * {@code (Connection, Minecraft, ServerData, Screen, boolean, Duration, Consumer, LevelLoadTracker,
 * TransferState)} - so {@code "<init>"} needs no descriptor here and Mixin cannot pick the wrong one.
 *
 * <p>Why a separate mixin config from the configuration-phase one: the phase is what a reader needs to
 * know, and this is the <b>login</b> listener. A login mixin listed in a config called
 * "...configuration..." is a config nobody can reason about later - the same argument that gave the
 * play-phase hook its own config on 2026-10-25.
 *
 * <h2>Why the handler now shadows {@code minecraft} and {@code connection} (2026-10-26)</h2>
 * The login-query addon needs both: the connection to send the answer on, and the client instance
 * the receiver is handed. Upstream shadows the same two fields for the same reason. Reading them
 * from the listener is also more correct than {@code Minecraft.getInstance()}, which is a lookup
 * of a singleton rather than the object this listener was built with - the two agree in this
 * client, and the field cannot disagree.
 *
 * <p>DISCONNECT is fired from the {@code onDisconnect} hook as of 2026-10-26, after the addon is
 * dropped, with the shadowed {@code minecraft} as the event's second argument. The anchor is
 * load-bearing and measured: {@code probe/clientcheck}'s {@code ConnectionDisconnectDrive} opens a
 * second real connection to the integrated server, gets its login rejected, ticks the client
 * connection (the same tick the host's own client uses for a pending connection) and requires this
 * event exactly once, while the ordinary login that joined the world must not fire it.
 */
@Mixin(ClientHandshakePacketListenerImpl.class)
public class ClientLoginListenerInit {

	@Shadow
	@Final
	private Minecraft minecraft;

	@Shadow
	@Final
	private Connection connection;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void forbric$createAddonAndFireLoginInit(CallbackInfo ci) {
		ClientHandshakePacketListenerImpl self = (ClientHandshakePacketListenerImpl) (Object) this;
		// Created BEFORE the event, for the same reason as the server side: a listener of INIT may
		// call ClientLoginNetworking.registerReceiver(...), which resolves the current login addon.
		ClientLoginQueryAddon.create(self, this.minecraft, this.connection);
		NetworkingProbe.fired("ClientLoginConnectionEvents.INIT");
		ClientLoginConnectionEvents.INIT.invoker().onLoginStart(self, this.minecraft);
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void forbric$releaseLoginQueryAddon(DisconnectionDetails details, CallbackInfo ci) {
		ClientHandshakePacketListenerImpl self = (ClientHandshakePacketListenerImpl) (Object) this;
		ClientLoginQueryAddon.release(self);
		// The ledger's own count: without it the module would print NEVER-FIRED for a source that did
		// fire. Then the event itself, at the same anchor upstream uses.
		NetworkingProbe.fired("ClientLoginConnectionEvents.DISCONNECT");
		ClientLoginConnectionEvents.DISCONNECT.invoker().onLoginDisconnect(self, this.minecraft);
	}
}
