package net.fabricmc.fabric.impl.networking;

/**
 * The client half of the ledger.
 *
 * <h2>Why this is a separate class, with a measured reason</h2>
 * The first version of this module declared the client-side constants from
 * {@link NetworkingProbe}'s static initialiser, exactly as
 * {@code fabric-events-interaction-v0}'s probe declares its client-side ones. That failed on the
 * dedicated server, and the failure is worth recording because it is invisible from the source:
 *
 * <pre>
 * FORBRIC_FABRIC_FAILURE phase=entrypoint mod=fabric-networking-api-v1
 *   error=java.lang.NoClassDefFoundError message=net/minecraft/client/multiplayer/ClientPacketListener
 *   at=ClientPlayConnectionEvents.lambda$static$0
 *    &lt;- ArrayBackedEvent.update
 *    &lt;- ArrayBackedEvent.&lt;init&gt;
 * </pre>
 *
 * <p>{@code EventFactory.createArrayBacked} calls {@code update()} from the event's constructor, and
 * {@code update()} invokes the listener-array factory. For a client event whose callback signature
 * names a client type, that first invocation <b>links</b> the inner lambda, whose descriptor
 * references {@code ClientPacketListener}. On a dedicated server the class cannot be resolved at
 * that point, so class initialisation of the whole ledger failed - which in turn made
 * {@code NativeBootstrap.install()} fail before it printed anything, and made every payload
 * registration throw {@code NoClassDefFoundError}. The symptom was "the module did not install",
 * three steps away from the cause.
 *
 * <p>Keeping the client declarations here fixes it structurally rather than by reordering: this
 * class is referenced only from {@code NetworkingClientBindings}, which runs only when
 * {@code net.minecraft.client.Minecraft} resolves. On a dedicated server the client ledger is
 * therefore not merely unfired, it is not loaded - and the module's own ledger says so by printing
 * only what this side wired.
 *
 * <p>The same discipline the rest of this module uses for {@code ClientSideDispatch}.
 */
final class NetworkingClientProbe {

	private NetworkingClientProbe() {
	}

	/** Force this class to initialise, running both the declarations and the loader check below. */
	static void touch() {
	}

	static {
		// The wired half: only this class names these constants on this side.
		NetworkingProbe.declareWired("ClientPlayConnectionEvents.JOIN");
		NetworkingProbe.declareWired("ClientPlayConnectionEvents.DISCONNECT");
		// Wired 2026-10-25: both fire during an ordinary client join, from method hooks in this
		// module's client mixins (ClientConfigurationListenerTracker and ClientPlayListenerInit).
		NetworkingProbe.declareWired("ClientPlayConnectionEvents.INIT");
		NetworkingProbe.declareWired("ClientConfigurationConnectionEvents.INIT");
		// Wired 2026-10-25, in the same series: the client LOGIN listener's constructor
		// (ClientLoginListenerInit) and the first configuration-phase custom payload
		// (ClientConfigurationPhaseStart). Both are method hooks on the client listener classes, so both
		// are declared here rather than in NetworkingProbe - this class is loaded only when
		// net.minecraft.client.Minecraft resolves.
		NetworkingProbe.declareWired("ClientLoginConnectionEvents.INIT");
		NetworkingProbe.declareWired("ClientConfigurationConnectionEvents.START");
		// Wired 2026-10-25, third and fourth entries of the same series: one hook at upstream's own
		// @At("NEW") anchor inside handleConfigurationFinished fires COMPLETE and then READY, which is
		// upstream's own order and its own call site (ClientConfigurationPhaseComplete).
		NetworkingProbe.declareWired("ClientConfigurationConnectionEvents.COMPLETE");
		NetworkingProbe.declareWired("ClientConfigurationConnectionEvents.READY");
		// The four Serverbound*ChannelEvents shapes, wired since 2026-10-24 by
		// NetworkRegistryChannelEventsMixin (the client branch of the same two public static
		// NetworkRegistry methods). They used to be declared REFUSED here, and every run printed
		// "recorded as refused, but the constant is not an unwired event: this ledger entry is stale" for
		// each of them - the ledger contradicting the tree. Declared for what they are; no wiring changed.
		NetworkingProbe.declareWired("ServerboundPlayChannelEvents.REGISTER");
		NetworkingProbe.declareWired("ServerboundPlayChannelEvents.UNREGISTER");
		NetworkingProbe.declareWired("ServerboundConfigurationChannelEvents.REGISTER");
		NetworkingProbe.declareWired("ServerboundConfigurationChannelEvents.UNREGISTER");

		// Wired 2026-10-26 with the login-query protocol: QUERY_START fires from
		// ClientLoginQueryAddon.handleQuery on the first query request, and query-answered counts an
		// answer this module actually sent. Both used to be refusals here.
		NetworkingProbe.declareWired("ClientLoginConnectionEvents.QUERY_START");
		NetworkingProbe.declareWired("ClientLoginNetworking.query-answered");

		// Wired 2026-10-26 with the client DISCONNECT drives. Login DISCONNECT fires from
		// ClientLoginListenerInit's onDisconnect; configuration DISCONNECT fires from
		// ClientConfigurationListenerTracker's onDisconnect. probe/clientcheck's
		// ConnectionDisconnectDrive drives both: a rejected second login to the integrated server, and a
		// second login that completes and is dropped at the first configuration payload. Both keep the
		// run's ordinary join as the negative control.
		NetworkingProbe.declareWired("ClientLoginConnectionEvents.DISCONNECT");
		NetworkingProbe.declareWired("ClientConfigurationConnectionEvents.DISCONNECT");

		// There is no refused event constant left in this module: every published networking event is
		// wired. The unwired ledger is kept (and prints unwired=0) so a future refusal has a place to
		// be declared rather than being added as a silent no-op.

		NetworkingProbe.reportOnce("client-ledger-loaded",
				"the client-side networking events are wired from method hooks in this module's client mixins"
						+ " and are observed by probe/run-native-fabric-client.ps1, which Quick-Plays into a real"
						+ " world and counts every one of them from a listener of its own. The dedicated-server"
						+ " harness observes none of them, which is why the ledger prints only what this side"
						+ " wired when the client is absent.");
	}
}
