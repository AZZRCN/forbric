package net.fabricmc.fabric.mixin.networking.configuration.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.network.DisconnectionDetails;

import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking;
import net.fabricmc.fabric.impl.networking.HostPayloadBridge;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps track of the client's <b>configuration</b> packet listener for as long as one exists.
 *
 * <h2>Why this has to exist (measured 2026-10-24, on a real client run)</h2>
 * {@code ClientConfigurationNetworking.canSend} resolved its listener from
 * {@code Minecraft.getInstance().getConnection()}. That method's return type is
 * {@code ClientPacketListener} - the <b>play</b> listener - and {@code javap} of the deployed client shows
 * no other accessor: during the configuration phase it answers {@code null}. So a Fabric client mixin
 * that legitimately calls {@code ClientConfigurationNetworking.canSend(...)} from inside the
 * configuration phase got:
 *
 * <pre>
 * java.lang.IllegalStateException: Cannot access the client configuration channel: the client is not in
 *   the configuration phase
 *   at ClientConfigurationNetworking.listener(ClientConfigurationNetworking.java:108)
 *   at ...ClientConfigurationPacketListenerImpl.handler$...$sendSupportedRecipeSerializers(...)
 *   at ...ClientConfigurationPacketListenerImpl.handleSelectKnownPacks(...)
 * </pre>
 *
 * which killed the client during login. The packet handler in that stack <b>is</b> a
 * {@code ClientConfigurationPacketListenerImpl}, so the listener existed - only the lookup was wrong.
 *
 * <p>This tracker is the configuration-phase counterpart of {@code getConnection()}: it records the
 * listener when one is constructed and clears it when that listener disconnects, so the lookup answers
 * with the object the game is actually using instead of a phase guess.
 */
@Mixin(ClientConfigurationPacketListenerImpl.class)
public abstract class ClientConfigurationListenerTracker {

	/**
	 * Records the listener AND fires {@code ClientConfigurationConnectionEvents.INIT}.
	 *
	 * <p>Wired 2026-10-25. This is upstream's own occasion: its
	 * {@code ClientConfigurationNetworkAddon.invokeInitEvent} runs from the addon's {@code lateInit},
	 * which its listener mixin calls at the RETURN of this same constructor. Measured with
	 * {@code javap -p} on the deployed jar: the only constructor is
	 * {@code ClientConfigurationPacketListenerImpl(Minecraft, Connection, CommonListenerCookie)}, and
	 * the class is client-only, so this needs no host event - the notification is a method hook.
	 *
	 * <p>The order matters and is kept: the listener is tracked FIRST, so a listener of the event can
	 * already use {@code ClientConfigurationNetworking.canSend(...)} from inside the callback. That is
	 * the exact hazard recorded on this class: a configuration-phase mixin that could not resolve its
	 * listener killed the client during login.
	 */
	@Inject(method = "<init>", at = @At("TAIL"))
	private void forbric$trackConfigurationListener(CallbackInfo ci) {
		// The record deadline on the client. This listener is constructed at the start of the
		// configuration phase, before it answers the host's ModdedNetworkQueryPayload with
		// ClientNetworkRegistry.onNetworkQuery - the read that snapshots PAYLOAD_REGISTRATIONS for this
		// connection. Closing the upgrade window here (not at NetworkRegistry.setup()) is what lets a
		// Fabric mod's onGameInit registration, which is inside Minecraft.<init> after
		// ClientModLoader.finish(), still take effect: at that moment no connection exists at all.
		HostPayloadBridge.noteNegotiationStarted();
		ClientConfigurationPacketListenerImpl self = (ClientConfigurationPacketListenerImpl) (Object) this;
		ClientConfigurationNetworking.trackConfigurationListener(self);
		// The ledger's own count, added 2026-10-25 with the rest of this series. Without it the module's
		// exit ledger reported ClientConfigurationConnectionEvents.INIT as NEVER-FIRED at the same time as
		// the client probe counted it: the event was dispatched but nobody told NetworkingProbe. A
		// counter that stays at zero is this module's evidence that a source never fired, so a counter that
		// is never incremented is worse than no counter at all.
		NetworkingProbe.fired("ClientConfigurationConnectionEvents.INIT");
		ClientConfigurationConnectionEvents.INIT.invoker()
				.onConfigurationInit(self, Minecraft.getInstance());
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void forbric$forgetConfigurationListener(DisconnectionDetails details, CallbackInfo ci) {
		ClientConfigurationPacketListenerImpl self = (ClientConfigurationPacketListenerImpl) (Object) this;
		ClientConfigurationNetworking.forgetConfigurationListener(self);
		// Added 2026-10-26. DISCONNECT is fired from the same anchor upstream uses: this listener's own
		// onDisconnect, which Connection.handleDisconnection reaches only when the connection ended
		// DURING configuration. The ledger's own count comes first for the same reason as INIT's
		// above: a source that fired but was never counted reads as NEVER-FIRED.
		NetworkingProbe.fired("ClientConfigurationConnectionEvents.DISCONNECT");
		ClientConfigurationConnectionEvents.DISCONNECT.invoker()
				.onConfigurationDisconnect(self, Minecraft.getInstance());
	}
}
