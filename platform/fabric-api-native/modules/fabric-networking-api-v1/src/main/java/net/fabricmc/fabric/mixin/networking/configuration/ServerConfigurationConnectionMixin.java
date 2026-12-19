package net.fabricmc.fabric.mixin.networking.configuration;

import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.network.Connection;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;

import net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents;
import net.fabricmc.fabric.impl.networking.HostPayloadBridge;
import net.fabricmc.fabric.impl.networking.NetworkingProbe;
import net.fabricmc.fabric.impl.networking.ReconfigurationState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fires {@link ServerConfigurationConnectionEvents}' three constants at the moments their Fabric
 * originals fire, which are <b>not</b> moments this host has events for 鈥?so the hooks are method
 * hooks into the configuration listener, exactly as upstream's
 * {@code ServerConfigurationPacketListenerImplMixin} does.
 *
 * <h2>Why each anchor is the faithful one (measured 2026-10-24, {@code javap -p -c})</h2>
 * The module used to refuse all three with the reason "this platform has no mod-event-bus facility".
 * That reason was about {@code RegisterConfigurationTasksEvent} being on FML's <i>mod</i> bus, not
 * about reachability, and it is the same mistake the entity-events refusals made: <b>the host has the
 * methods</b>. The bytecode of the deployed
 * {@code net.minecraft.server.network.ServerConfigurationPacketListenerImpl} decides each anchor:
 *
 * <ul>
 *   <li><b>BEFORE_CONFIGURE</b> at {@code startConfiguration} HEAD. That method's whole body is three
 *       sends 鈥?{@code MinecraftUnregisterPayload}, {@code MinecraftRegisterPayload} and
 *       {@code ModdedNetworkQueryPayload} 鈥?followed by {@code ClientboundPingPacket(0x..)}. It is
 *       literally "here is my channel list, tell me yours", which is upstream's
 *       {@code preConfiguration()} moment to the instruction.</li>
 *   <li><b>CONFIGURE</b> at {@code runConfiguration} HEAD, and this is the measurement that matters.
 *       {@code startConfiguration} does <b>not</b> call {@code runConfiguration}; the call comes from
 *       {@code handlePong} once the client answers the ping (offset 30 of that method, after
 *       {@code NetworkRegistry.initializeOtherConnection} / {@code initializeNeoForgeConnection} have
 *       settled the peer's channel list). So at {@code runConfiguration} HEAD the peer's channels are
 *       <b>known</b>, which is exactly what a listener calling
 *       {@code ServerConfigurationNetworking.canSend(handler, id)} needs 鈥?firing CONFIGURE at
 *       {@code startConfiguration} HEAD instead would silently answer {@code false} to every such
 *       call and a mod's task would never be queued. That is the false fix this anchor avoids.</li>
 *   <li><b>DISCONNECT</b> at {@code onDisconnect} HEAD, which is the method the host calls for a
 *       connection that ends <i>during</i> configuration 鈥?the case upstream's constant exists for and
 *       that {@code PlayerEvent.PlayerLoggedOutEvent} misses entirely.</li>
 * </ul>
 *
 * <p>One named divergence: this host queues the host's own configuration tasks by posting
 * {@code RegisterConfigurationTasksEvent} at offset 61 of {@code runConfiguration} and then
 * {@code Queue.addAll}ing them. Our CONFIGURE fires at HEAD, i.e. a mod's
 * {@code handler.addTask(...)} is appended to the queue <i>before</i> the host's tasks are added, where
 * upstream appends it after Fabric's own optional tasks. Both run before {@code startNextTask}, and the
 * queue is FIFO in both, so the only observable difference is task order among tasks that do not
 * depend on each other. It is recorded in the module manifest.
 * <p>Access to {@code server}: the mixin <b>extends</b> {@link ServerCommonPacketListenerImpl}, the
 * target's own superclass, so the {@code protected final MinecraftServer server} field is inherited and
 * reachable as {@code this.server}. {@code @Shadow} was tried first and Mixin rejected it -
 * <em>"@Shadow field server was not located in the target class
 * net.minecraft.server.network.ServerConfigurationPacketListenerImpl"</em> - which is the measurement
 * behind this shape: the field is declared on the superclass, not on the target, and Mixin does not
 * resolve a shadow field through the hierarchy here. Extending the superclass is Mixin's own answer for
 * inherited members, and it keeps the access compile-checked: if the host ever made {@code server}
 * private, this class would stop compiling instead of failing at APPLY.
 */
@Mixin(ServerConfigurationPacketListenerImpl.class)
public abstract class ServerConfigurationConnectionMixin extends ServerCommonPacketListenerImpl {

	protected ServerConfigurationConnectionMixin(MinecraftServer server, Connection connection,
			CommonListenerCookie cookie) {
		super(server, connection, cookie);
	}

	@Inject(method = "startConfiguration", at = @At("HEAD"))
	private void forbric$beforeConfigure(CallbackInfo ci) {
		// The record deadline, not the registration-window deadline. This method's first statement
		// reads PAYLOAD_REGISTRATIONS (getInitialServerUnregisterChannels), and the configuration
		// phase that follows freezes the negotiated payload set for this connection. From this HEAD on,
		// a registration record must not be rewritten - which is why the upgrade window is closed
		// here rather than at NetworkRegistry.setup(): a Fabric mod's game-init registration
		// (litematica's onGameInit is the measured case) is after setup() but before any connection,
		// and is still honoured.
		HostPayloadBridge.noteNegotiationStarted();
		// The ledger's own count. Added 2026-10-26: this hook used to dispatch the event without
		// incrementing the probe, so the exit ledger printed NEVER-FIRED for a source that may well
		// have fired - the one thing a "never fired" counter must not do.
		NetworkingProbe.fired("ServerConfigurationConnectionEvents.BEFORE_CONFIGURE");
		ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.invoker()
				.onSendConfiguration((ServerConfigurationPacketListenerImpl) (Object) this, this.server);
	}

	@Inject(method = "runConfiguration", at = @At("HEAD"))
	private void forbric$configure(CallbackInfo ci) {
		NetworkingProbe.fired("ServerConfigurationConnectionEvents.CONFIGURE");
		ServerConfigurationConnectionEvents.CONFIGURE.invoker()
				.onSendConfiguration((ServerConfigurationPacketListenerImpl) (Object) this, this.server);
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void forbric$disconnect(DisconnectionDetails details, CallbackInfo ci) {
		// An abandoned reconfiguration ends here - the client never finished configuration, or the
		// connection dropped during it. Clearing before the event is dispatched means a DISCONNECT
		// listener already sees isReconfiguring() as false, which is the honest answer: this
		// connection is no longer reconfiguring, it is gone.
		ReconfigurationState.clear(this.connection);
		NetworkingProbe.fired("ServerConfigurationConnectionEvents.DISCONNECT");
		ServerConfigurationConnectionEvents.DISCONNECT.invoker()
				.onConfigureDisconnect((ServerConfigurationPacketListenerImpl) (Object) this, this.server);
	}

	/**
	 * Clear the per-connection reconfiguration flag when configuration completes.
	 *
	 * <h2>Why the anchor is {@code handleConfigurationFinished} and not a named constant</h2>
	 * Upstream's {@code ServerConfigurationConnectionEvents} in the version this module stands in
	 * for ({@code fabric-networking-api-v1 6.3.4}) declares {@code BEFORE_CONFIGURE},
	 * {@code CONFIGURE} and {@code DISCONNECT} - there is <b>no</b> server-side COMPLETE constant to
	 * fire (measured from the upstream source, and the same three constants this module publishes).
	 * The completion moment itself is reachable: this handler is the client's
	 * {@code ServerboundFinishConfigurationPacket} path, whose HEAD is where the host stops accepting
	 * configuration work and starts returning the player to the world. Clearing here is therefore
	 * "when configuration completes" without inventing an API upstream does not have; the drive
	 * observes the clear as the gap between the re-entered CONFIGURE (true) and the new play
	 * listener (false).
	 *
	 * <p>This runs for a first join too, where no flag is set; {@link ReconfigurationState#clear}
	 * is a no-op then.
	 */
	@Inject(method = "handleConfigurationFinished", at = @At("HEAD"))
	private void forbric$completeConfiguration(ServerboundFinishConfigurationPacket packet, CallbackInfo ci) {
		ReconfigurationState.clear(this.connection);
	}
}
