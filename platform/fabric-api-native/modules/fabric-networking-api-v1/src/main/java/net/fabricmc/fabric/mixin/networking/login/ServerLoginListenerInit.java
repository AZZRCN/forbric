package net.fabricmc.fabric.mixin.networking.login;

import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.login.ServerLoginQueryAddon;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Creates the login-query state for a connection and fires {@link ServerLoginConnectionEvents#INIT}.
 *
 * <p>Wired 2026-10-25 at <b>upstream's own anchor</b>: upstream's
 * {@code ServerLoginPacketListenerImplMixin} carries
 * {@code @Inject(method = "<init>", at = @At("RETURN"))} and calls its login addon's {@code lateInit} there
 * (read with {@code javap -p -v} on {@code fabric-networking-api-v1-6.3.4+2989c6a09e.jar}). The deployed
 * {@code ServerLoginPacketListenerImpl} declares exactly one constructor - measured with {@code javap -p}
 * on {@code minecraft-patched-26.2.0.88.jar}:
 * {@code (MinecraftServer, Connection, boolean)} - so {@code "<init>"} needs no descriptor.
 *
 * <p>The handler declares the constructor's three arguments and the callback, so the descriptor is also
 * checked by javac: a host release that changed the constructor would stop this class compiling rather
 * than fail at APPLY with a selector that no longer matches.
 *
 * <h2>Order: the addon exists before INIT fires (added 2026-10-26)</h2>
 * Upstream creates its addon first and calls {@code lateInit} - which fires INIT - second, and the
 * order is load-bearing rather than tidy: a listener of INIT is allowed to call
 * {@code ServerLoginNetworking.getSender(listener)} or {@code registerReceiver(listener, ...)},
 * and both need the addon. Creating it after the event would hand those listeners an
 * {@code IllegalStateException} for a connection that is perfectly alive.
 *
 * <p>The {@code onDisconnect} hook is the other half: the addon is dropped when the connection
 * ends, so {@code ServerLoginNetworking.getSender} on a dead listener refuses instead of sending
 * into a closed connection. <b>DISCONNECT is fired from the same hook, added 2026-10-26</b>, after
 * the addon is dropped: the connection is already closed at this point, so a listener must not try
 * to send on it. The anchor is load-bearing and measured - the acceptance test mod's
 * {@code LoginDisconnectDrive} drops a real client connection mid-login and requires this event to
 * fire exactly once for it, with the peer-caused disconnect reason on the connection, and requires
 * a completed login in the same run NOT to fire it.
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public class ServerLoginListenerInit {

	/**
	 * The server this listener was built for.
	 *
	 * <p>{@code @Shadow} is the right tool here and is also what makes the wiring compile-checked:
	 * the field is declared on the target itself (measured with {@code javap -p}: {@code private
	 * final net.minecraft.server.MinecraftServer server}). If a host release moved it to a
	 * superclass, this class would stop applying rather than fire DISCONNECT with a guessed server.
	 */
	@Shadow
	@Final
	private MinecraftServer server;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void forbric$createAddonAndFireLoginInit(MinecraftServer server, Connection connection,
			boolean isLocallyConnected, CallbackInfo ci) {
		ServerLoginPacketListenerImpl self = (ServerLoginPacketListenerImpl) (Object) this;
		ServerLoginQueryAddon.create(self, connection, server);
		// The ledger's own count. Without it the module's exit ledger would report INIT as
		// NEVER-FIRED at the same time as a probe counted it.
		NetworkingProbe.fired("ServerLoginConnectionEvents.INIT");
		ServerLoginConnectionEvents.INIT.invoker().onLoginInit(self, server);
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void forbric$releaseLoginQueryAddon(DisconnectionDetails details, CallbackInfo ci) {
		ServerLoginPacketListenerImpl self = (ServerLoginPacketListenerImpl) (Object) this;
		ServerLoginQueryAddon.release(self);
		// The ledger's own count, for the same reason as INIT's above: without it the module would
		// print NEVER-FIRED for a source that did fire.
		NetworkingProbe.fired("ServerLoginConnectionEvents.DISCONNECT");
		ServerLoginConnectionEvents.DISCONNECT.invoker().onLoginDisconnect(self, this.server);
	}
}
