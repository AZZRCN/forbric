package net.fabricmc.fabric.impl.networking;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import net.neoforged.neoforge.network.handling.IPayloadHandler;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.PayloadRegistration;

/**
 * The single host-internal seam this module needs, and the <b>two different deadlines</b> it
 * actually has.
 *
 * <h2>1. The registration window: what {@code setup} is, and who closes it</h2>
 * NeoForge accepts {@code NetworkRegistry.register} only while its static {@code setup} flag is
 * false. {@code NetworkRegistry.setup()} posts {@code RegisterPayloadHandlersEvent} and then sets
 * {@code setup = true}; {@code register} throws {@code UnsupportedOperationException} for every later
 * call.
 *
 * <p><b>Who closes it, measured on the deployed 26.2.0.88 artifacts</b> (not on a clone): the flag is
 * set by the FML init task literally named {@code "Network registry lock"}, whose method reference is
 * {@code NetworkRegistry::setup}. That task is the <b>last statement of
 * {@code CommonModLoader.load(Runnable)}</b> - after {@code FMLCommonSetupEvent},
 * {@code FMLClientSetupEvent}, the "Registration events" task, {@code InterModEnqueueEvent},
 * {@code InterModProcessEvent} and {@code FMLLoadCompleteEvent}. An earlier revision of this file
 * read the task list of {@code CommonModLoader.begin} and concluded the lock task ran before
 * {@code FMLCommonSetupEvent}; that was wrong about the method (the task lives in {@code load}, not
 * {@code begin}) while its runtime measurement - window still open at P09 - was the correct half.
 *
 * <p><b>When that is, relative to a Fabric mod's registration moments.</b>
 * <ul>
 *   <li><b>Client.</b> {@code CommonModLoader.load} runs from {@code ClientModLoader.finish()}, which
 *       the host injects into {@code Minecraft.<init>} (patched bytecode offset 3081). Forbric drives
 *       Fabric's {@code main} entrypoint from {@code FMLCommonSetupEvent} (node P09) and Fabric's
 *       {@code client} entrypoint at the Fabric Loader anchor inside the same constructor (offset
 *       541). So {@code onInitialize} and {@code onInitializeClient} run while the window is
 *       <b>open</b>; measured, the module prints {@code hostRegistrationWindowOpen=true} at P09.</li>
 *   <li>Still inside {@code Minecraft.<init>}, after {@code finish()} has returned, malilib-family
 *       mods run their {@code onGameInit} from their own Minecraft mixin. That is the first
 *       Fabric-legal registration moment that is <b>after</b> the close - and it is the case this
 *       class was extended for: litematica's {@code EntityDataManager.onGameInit} registers the
 *       <b>first</b> direction of {@code servux:litematics} (which takes the release-lock path below)
 *       and then the <b>second</b> direction of the same id in the same method call, which used to
 *       hit the refusal this file raises for an upgrade.</li>
 *   <li><b>Server.</b> {@code ServerModLoader.load} runs {@code begin} and then {@code load} before
 *       the {@code MinecraftServer} object exists, so every Fabric entrypoint is inside the window and
 *       a later lifecycle event (for example {@code ServerLifecycleEvents.SERVER_STARTING}, fired from
 *       NeoForge's {@code ServerAboutToStartEvent}) is after it.</li>
 *   <li>{@code ClientPlayConnectionEvents.INIT} / {@code ServerPlayConnectionEvents.INIT} fire when
 *       the play listener is constructed, i.e. <b>after</b> the configuration phase has already
 *       negotiated the payload set.</li>
 * </ul>
 *
 * <h2>2. The record deadline, which is the one that matters for an upgrade</h2>
 * The host builds a {@code NetworkPayloadSetup} per connection from the live
 * {@code PAYLOAD_REGISTRATIONS} when the configuration phase starts
 * ({@code NetworkRegistry.initializeNeoForgeConnection} / {@code initializeOtherConnection}), and a
 * payload that arrives on a channel outside that set is refused by {@code handleModdedPayload}. After
 * that read, rewriting a registration's {@code flow} or version cannot retroactively appear in the
 * per-connection setup, and a peer that negotiated the old framing would disagree with the new codec.
 * That is the genuine deadline for a record rewrite - <b>not</b> {@code setup}.
 *
 * <p>So the two deadlines are separated explicitly. {@link #noteNegotiationStarted()} is called from
 * the first configuration-phase hook on each side (server
 * {@code ServerConfigurationPacketListenerImpl.startConfiguration} HEAD, immediately before the
 * method reads {@code PAYLOAD_REGISTRATIONS}; client
 * {@code ClientConfigurationPacketListenerImpl} constructor RETURN, before the client answers NeoForge's
 * {@code ModdedNetworkQueryPayload} from the same map). {@link #upgradeToBidirectional} is allowed at
 * any time <b>before</b> that, even when {@code setup} is already true, and refused by name
 * afterwards. A second-direction registration from a game-init path - the measured litematica case -
 * is therefore performed exactly as Fabric performs it; one from
 * {@code ClientPlayConnectionEvents.INIT} is refused because the record it would rewrite has already
 * been negotiated.
 *
 * <h2>What this class does about the window itself</h2>
 * The window closing point is the host's and this module does not move it. Instead {@link #register}
 * calls <b>NeoForge's own</b> public {@code NetworkRegistry.register} with the static lock released
 * for the duration of the call. The registration itself is not reimplemented: the same method
 * creates the same {@code PayloadRegistration}, writes the same entry into the same
 * {@code PAYLOAD_REGISTRATIONS} map and the same handler maps, with the same validation. Only the
 * moment differs.
 *
 * <p>The subclassing is not reflection: {@code setup}, {@code PAYLOAD_REGISTRATIONS} and
 * {@code register} are declared {@code protected static} on a non-final class with a
 * {@code protected} constructor, so a subclass may use them, and every use is checked by
 * {@code javac} at build time. If a future host release makes them private or final, this class stops
 * compiling - it cannot silently degrade.
 *
 * <p>The effect is <b>verified, not assumed</b>: {@link PayloadTypeRegistryImpl} resolves the channel
 * back through the public {@code NetworkRegistry.getCodec} after every registration and fails loudly
 * if it is absent.
 */
public final class HostPayloadBridge extends NetworkRegistry {

	private static final Object LOCK = new Object();

	static final String WINDOW_REASON =
			"NeoForge accepts a payload registration only from inside the mod-bus event"
					+ " RegisterPayloadHandlersEvent: NetworkRegistry.register checks a static 'setup' flag and throws"
					+ " UnsupportedOperationException for every later call, and NetworkRegistry.setup() sets that flag"
					+ " as the last step of CommonModLoader.load(), after FMLCommonSetupEvent. MEASURED on the deployed"
					+ " host: at P09 - the node at which Forbric drives Fabric's main entrypoint (FMLCommonSetupEvent) -"
					+ " the flag is still false, so a Fabric mod's PayloadTypeRegistry registration goes through the"
					+ " host's own public path with no intervention at all. This module only releases the flag when it is"
					+ " set, which happens for a registration made later than P09 (on the client, after"
					+ " ClientModLoader.finish() inside Minecraft.<init>; on the server, after ServerModLoader.load), and"
					+ " reports that case rather than hiding it. Every registration, whichever path it took, is verified"
					+ " afterwards through the public NetworkRegistry.getCodec and throws if the channel did not take"
					+ " effect.";

	/**
	 * True once a configuration phase has begun on this side, i.e. from the moment the host starts
	 * reading {@code PAYLOAD_REGISTRATIONS} to build a connection's negotiated payload set. Guarded by
	 * {@link #LOCK}, together with {@link #upgradeToBidirectional}: setting this flag and rewriting a
	 * record therefore cannot interleave, which is what keeps a negotiation read from seeing half of
	 * an upgrade.
	 */
	private static boolean negotiationStarted;

	private HostPayloadBridge() {
		super();
	}

	/** Whether NeoForge's registration window is still open. */
	public static boolean windowOpen() {
		synchronized (LOCK) {
			return !setup;
		}
	}

	/**
	 * Close the <b>record</b> window: from here on no registration may be rewritten, because the host
	 * has started freezing per-connection payload sets from these maps.
	 *
	 * <p>Idempotent, and called from the first configuration-phase hook on each side. It is deliberately
	 * a separate flag from {@code setup}: a Fabric mod's game-init registration happens after
	 * {@code setup} and before this, and must still be honoured.
	 */
	public static void noteNegotiationStarted() {
		synchronized (LOCK) {
			negotiationStarted = true;
		}
	}

	/** Whether a connection has begun reading the payload maps; see {@link #noteNegotiationStarted()}. */
	public static boolean negotiationStarted() {
		synchronized (LOCK) {
			return negotiationStarted;
		}
	}

	/**
	 * Register a payload type through NeoForge's own registration, whether or not the window is open.
	 *
	 * @param serverboundHandler the handler for traffic arriving at the server, or {@code null}
	 * @param clientboundHandler the handler for traffic arriving at the client, or {@code null}
	 * @return {@code true} if the window had closed and the lock had to be released for this call
	 */
	public static <T extends CustomPacketPayload, B extends FriendlyByteBuf> boolean register(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec, IPayloadHandler<T> serverboundHandler,
			IPayloadHandler<T> clientboundHandler, ConnectionProtocol protocol, PacketFlow flow, String version,
			boolean optional) {
		synchronized (LOCK) {
			boolean locked = setup;

			if (!locked) {
				NetworkRegistry.register(type, codec, serverboundHandler, clientboundHandler, List.of(protocol),
						Optional.of(flow), version, optional);
				return false;
			}

			setup = false;

			try {
				NetworkRegistry.register(type, codec, serverboundHandler, clientboundHandler, List.of(protocol),
						Optional.of(flow), version, optional);
			} finally {
				setup = true;
			}

			return true;
		}
	}

	/**
	 * Turn a one-direction host registration into a bidirectional one, in place.
	 *
	 * <p>This exists because the host has no second registration slot for an identifier
	 * ({@code PAYLOAD_REGISTRATIONS} is keyed by {@code (protocol, id)}), while Fabric lets one id carry a
	 * different payload class in each direction. The first direction is registered normally through
	 * {@link #register}; the second adds its handler and its codec direction here and then replaces the
	 * record with one whose {@code flow} is empty, which is the host's documented way to say "this codec
	 * serves both directions" ({@code PayloadRegistration.matchesFlow} returns true for an empty flow).
	 *
	 * <p>Order matters and is not cosmetic: the handler is installed <b>first</b>, then the codec learns
	 * the direction, and only then is the record replaced. The record is what advertises the direction,
	 * so there is never a moment where a codec is advertised for a direction with no handler. If the
	 * order were reversed, a payload arriving between the writes would resolve a codec for a direction
	 * that has no handler, and the host's dispatch would log "no registration; disconnecting" and drop
	 * the connection.
	 *
	 * <p><b>The version is NOT changed (corrected 2026-11-23).</b> This method used to bump it to
	 * {@code 1+forbric-bidir} on the theory that an endpoint with the other arity would then be refused
	 * by the host's own {@code NetworkComponentNegotiator}. That guard only exists between two NeoForge
	 * peers: a real Fabric peer negotiates its channels through Fabric's {@code minecraft:register}
	 * protocol and advertises version {@code 1}, so it never saw the bump - while the framing difference
	 * the bump was supposed to protect against was written on the wire unconditionally. Both the bump and
	 * that framing are gone: the wire is Fabric's {@code [identifier][body]} in every case, the direction
	 * is chosen from the packet being handled ({@link PayloadDirection}), and the record keeps the
	 * version the payload was registered with. See {@link SharedIdPayloadCodec}.
	 *
	 * <p>Timing: this is legal until {@link #noteNegotiationStarted()}, <b>even if {@code setup} is
	 * already true</b>. Before the first configuration phase the host has not read the record, so
	 * replacing it is indistinguishable from having registered it inside the window. After the first
	 * configuration phase it is refused, by name, because the per-connection payload set was already
	 * built from the old record.
	 *
	 * @param codec          the multiplexing codec already installed as this id's host codec
	 * @param directionCodec the codec for the direction being added
	 * @return {@code true} if NeoForge's registration window had closed when the upgrade arrived (the
	 *         upgrade was still performed, because no connection had begun negotiating yet)
	 */
	public static boolean upgradeToBidirectional(CustomPacketPayload.Type<?> type, ConnectionProtocol protocol,
			PacketFlow addedFlow, IPayloadHandler<?> handler, SharedIdPayloadCodec codec,
			StreamCodec<? super FriendlyByteBuf, ? extends CustomPacketPayload> directionCodec) {
		synchronized (LOCK) {
			if (negotiationStarted) {
				throw new IllegalStateException("[Forbric] payload id " + type.id() + " is being upgraded to"
						+ " bidirectional after a connection has begun NeoForge's configuration phase, where the"
						+ " host reads and freezes this connection's payload set from the registration map. The"
						+ " upgrade would rewrite a record that connection - and possibly its peer - has already"
						+ " negotiated, so it is refused rather than performed late: a payload on the new direction"
						+ " would be framed differently from what the peer negotiated, and the host would reject it"
						+ " as an unknown or unaccepted channel. Register both directions from the entrypoint or from"
						+ " a game-init path that runs before the first connection, which is where Fabric mods"
						+ " register them. " + WINDOW_REASON);
			}

			boolean late = setup;

			Map<Identifier, PayloadRegistration<?>> byProtocol = PAYLOAD_REGISTRATIONS.get(protocol);

			if (byProtocol == null) {
				throw new IllegalStateException("[Forbric] no payload registrations for protocol " + protocol);
			}

			PayloadRegistration<?> current = byProtocol.get(type.id());

			if (current == null) {
				throw new IllegalStateException("[Forbric] cannot upgrade payload id " + type.id()
						+ ": no registration exists for " + protocol + "; the first direction must be"
						+ " registered before the second");
			}

			if (current.flow().isPresent() && current.flow().get() == addedFlow) {
				throw new IllegalArgumentException("[Forbric] payload id " + type.id() + " is already registered"
						+ " for " + addedFlow + "; Fabric allows one registration per (protocol, direction, id)");
			}

			addHandler(protocol, addedFlow, type, handler);

			// The codec direction is added after the handler and before the record: the record is what
			// advertises the direction, so no observer can see "both directions" without a handler.
			codec.addDirection(addedFlow, type, directionCodec);

			// Raw constructor on purpose: the record is generic in the payload type, and the current
			// registration's own type parameter is a wildcard by the time it is read back out of the host
			// map. Every component is copied from that registration, so nothing is widened but the flow -
			// in particular the version is kept as registered: the framing no longer differs per arity,
			// so a version difference would only make two of our own peers refuse each other.
			@SuppressWarnings({ "unchecked", "rawtypes" })
			PayloadRegistration<?> upgraded = new PayloadRegistration(current.type(), current.codec(),
					current.protocols(), Optional.empty(), current.version(), current.optional());

			byProtocol.put(type.id(), upgraded);

			return late;
		}
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static void addHandler(ConnectionProtocol protocol, PacketFlow flow, CustomPacketPayload.Type<?> type,
			IPayloadHandler<?> handler) {
		if (handler == null) {
			throw new IllegalArgumentException("[Forbric] payload id " + type.id() + " has no handler for "
					+ flow + "; a bidirectional registration must supply both");
		}

		registerHandler(flow == PacketFlow.SERVERBOUND ? SERVERBOUND_HANDLERS : CLIENTBOUND_HANDLERS, protocol,
				flow, (CustomPacketPayload.Type) type, (IPayloadHandler) handler);
	}

	/** Whether the host has a handler installed for this id in both directions. Used by the guard. */
	public static boolean handlersInstalled(ConnectionProtocol protocol, Identifier id) {
		synchronized (LOCK) {
			Map<Identifier, IPayloadHandler<?>> serverbound = SERVERBOUND_HANDLERS.get(protocol);
			Map<Identifier, IPayloadHandler<?>> clientbound = CLIENTBOUND_HANDLERS.get(protocol);

			return serverbound != null && clientbound != null && serverbound.containsKey(id)
					&& clientbound.containsKey(id);
		}
	}

	/** The version the host will negotiate for this id, or {@code null} if it is not registered. */
	public static String registeredVersion(ConnectionProtocol protocol, Identifier id) {
		synchronized (LOCK) {
			Map<Identifier, PayloadRegistration<?>> byProtocol = PAYLOAD_REGISTRATIONS.get(protocol);

			if (byProtocol == null) {
				return null;
			}

			PayloadRegistration<?> registration = byProtocol.get(id);

			return registration == null ? null : registration.version();
		}
	}
}
