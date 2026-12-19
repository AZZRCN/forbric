package net.fabricmc.fabric.impl.networking;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntSupplier;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import net.neoforged.neoforge.network.handling.IPayloadHandler;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

/**
 * The four registries {@link PayloadTypeRegistry} hands out, and the registration that backs them.
 *
 * <h2>Why the registration is proven rather than assumed</h2>
 * The registration goes through {@link HostPayloadBridge} because a Fabric mod's registration can
 * arrive both before and after NeoForge closes its registration window (see that class for the
 * measured call chain and for the second, later deadline that governs a record upgrade). A
 * registration that silently did nothing would be the worst possible outcome: the mod would believe
 * its channel exists, the server would hand every payload of that type to the host's
 * {@code DiscardedPayload} fallback, and the only symptom would be payloads that never arrive. So
 * every registration is followed by resolving the channel back through the <b>public</b>
 * {@code NetworkRegistry.getCodec(id, protocol, flow)} and throwing if it is absent.
 */
public final class PayloadTypeRegistryImpl<B extends FriendlyByteBuf> implements PayloadTypeRegistry<B> {

	/** The host's own default payload ceiling; recorded for {@code register} rather than invented. */
	public static final String HOST_DEFAULT = "-1";

	/**
	 * One multiplexing codec per {@code (protocol, id)}, so the second direction of an id can be added to
	 * the codec the host already holds. Keyed WITHOUT the flow on purpose: that is the whole point.
	 */
	private static final Map<String, SharedIdPayloadCodec> SHARED =
			Collections.synchronizedMap(new LinkedHashMap<>());

	private static final PayloadTypeRegistryImpl<RegistryFriendlyByteBuf> SERVERBOUND_PLAY =
			new PayloadTypeRegistryImpl<>(ConnectionProtocol.PLAY, PacketFlow.SERVERBOUND);
	private static final PayloadTypeRegistryImpl<RegistryFriendlyByteBuf> CLIENTBOUND_PLAY =
			new PayloadTypeRegistryImpl<>(ConnectionProtocol.PLAY, PacketFlow.CLIENTBOUND);
	private static final PayloadTypeRegistryImpl<FriendlyByteBuf> SERVERBOUND_CONFIGURATION =
			new PayloadTypeRegistryImpl<>(ConnectionProtocol.CONFIGURATION, PacketFlow.SERVERBOUND);
	private static final PayloadTypeRegistryImpl<FriendlyByteBuf> CLIENTBOUND_CONFIGURATION =
			new PayloadTypeRegistryImpl<>(ConnectionProtocol.CONFIGURATION, PacketFlow.CLIENTBOUND);

	private final ConnectionProtocol protocol;
	private final PacketFlow flow;

	private PayloadTypeRegistryImpl(ConnectionProtocol protocol, PacketFlow flow) {
		this.protocol = protocol;
		this.flow = flow;
	}

	public static PayloadTypeRegistry<RegistryFriendlyByteBuf> serverboundPlay() {
		return SERVERBOUND_PLAY;
	}

	public static PayloadTypeRegistry<RegistryFriendlyByteBuf> clientboundPlay() {
		return CLIENTBOUND_PLAY;
	}

	public static PayloadTypeRegistry<FriendlyByteBuf> serverboundConfiguration() {
		return SERVERBOUND_CONFIGURATION;
	}

	public static PayloadTypeRegistry<FriendlyByteBuf> clientboundConfiguration() {
		return CLIENTBOUND_CONFIGURATION;
	}

	@Override
	public <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> register(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec) {
		return register0(type, codec, HOST_DEFAULT);
	}

	@Override
	public <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> registerLarge(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec, int sizeLimit) {
		return register0(type, codec, Integer.toString(sizeLimit));
	}

	@Override
	public <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> registerLarge(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec, IntSupplier sizeLimit) {
		return register0(type, codec, Integer.toString(sizeLimit.getAsInt()));
	}

	private <T extends CustomPacketPayload> CustomPacketPayload.TypeAndCodec<? super B, T> register0(
			CustomPacketPayload.Type<T> type, StreamCodec<? super B, T> codec, String sizeLimit) {
		IPayloadHandler<T> handler = NetworkingImpl.handler(protocol, flow);

		// Upstream's own duplicate rule and exception type. Keyed by (protocol, FLOW, id), not by id:
		// Fabric keeps four independent tables, so the same id in the other direction is legal and is
		// what a mod such as fabric-recipe-api-v1 actually does. The host, by contrast, has one slot per
		// (protocol, id), so that case is what SharedIdPayloadCodec exists for.
		if (NetworkingImpl.hasType(type.id(), protocol, flow)) {
			throw new IllegalArgumentException("Packet type " + type + " is already registered!");
		}

		NetworkingProbe.reportOnce("payload-registration-path",
				"payload types are registered through NeoForge's own NetworkRegistry.register. MEASURED at P09 on"
						+ " the deployed host: the host's registration window is still OPEN at that node, so no"
						+ " divergence is reported for the normal case - the registration is the host's own, at the"
						+ " host's own moment. If this module ever has to release the host's static lock because a"
						+ " registration arrives after the window closed, that case is reported separately and by"
						+ " name (payload-registration-after-window). Every registration, whichever path it took, is"
						+ " verified afterwards through the public NetworkRegistry.getCodec and throws if the channel"
						+ " did not take effect.");

		SharedIdPayloadCodec shared = SHARED.get(key(protocol, type.id()));

		if (shared != null) {
			// SECOND direction of an id the host can only hold once. The codec object is already
			// installed in the host's registration. The bridge adds the direction to the codec, installs
			// the handler and widens the host record to flow=empty as one LOCK-protected step, so a
			// concurrent configuration-phase read cannot see a half-applied upgrade. It is allowed after
			// NetworkRegistry.setup() has closed the registration window, because the record has not
			// been read by any connection yet - and refused, by name, once one has.
			boolean lateUpgrade = HostPayloadBridge.upgradeToBidirectional(type, protocol, flow, handler, shared,
					(StreamCodec<? super FriendlyByteBuf, ? extends CustomPacketPayload>) codec);

			if (lateUpgrade) {
				NetworkingProbe.reportOnce("payload-upgrade-after-window",
						"payload id " + type.id() + " had its SECOND direction (" + flow + ") registered for "
								+ protocol + " AFTER NeoForge's registration window had closed, but BEFORE any"
								+ " connection had begun the configuration phase that reads these records. The"
								+ " upgrade was therefore performed, exactly as Fabric performs a second"
								+ " PayloadTypeRegistry.register: the host record now advertises both directions"
								+ " with the version the payload was registered with. This is the litematica"
								+ " onGameInit shape. If the same registration had arrived after a connection began"
								+ " negotiating, it would be refused by name instead. " + HostPayloadBridge.WINDOW_REASON);
			}

			if (!HostPayloadBridge.handlersInstalled(protocol, type.id())) {
				throw new IllegalStateException("[Forbric] fabric-networking-api-v1: payload id " + type.id()
						+ " was upgraded to bidirectional but the host does not have a handler in both"
						+ " directions; the second direction would decode and then be dropped at dispatch.");
			}

			NetworkingImpl.recordType(type.id(), protocol, flow, sizeLimit);
			verifyBothDirectionsDecodable(type);

			NetworkingProbe.reportOnce("shared-id:" + type.id(),
					"payload id " + type.id() + " is registered in BOTH directions, which Fabric allows and the"
							+ " host registry cannot hold. ONE host registration now carries a multiplexing codec:"
							+ " direction " + flow + " was added to it and the host record was widened to"
							+ " flow=empty. The WIRE framing is Fabric's: [identifier][body], with no direction byte"
							+ " and no version change. The codec selects the direction's class from the packet being"
							+ " handled (NetworkRegistry.getCodec's own PacketFlow, recorded by"
							+ " NetworkRegistryPayloadFlowMixin), which is exactly how Fabric's two independent"
							+ " per-direction tables decide. An endpoint that registered the id in only one direction"
							+ " decodes the other one as the host's DiscardedPayload, as Fabric drops a payload it has"
							+ " no type for. Single-direction ids are untouched by this class. See"
							+ " SharedIdPayloadCodec.");

			NetworkingProbe.fired("payload-type:" + protocol + "/" + flow);
			@SuppressWarnings("unchecked")
			StreamCodec<B, T> exactSecond = (StreamCodec<B, T>) codec;
			return new CustomPacketPayload.TypeAndCodec<>(type, exactSecond);
		}

		// The host registration is typed on the payload Type, but the codec installed for it is the
		// multiplexing one, whose element type is CustomPacketPayload. Erasing the Type and the handler to
		// that supertype is what lets the two meet. This is a compile-time bridge and not a claim about
		// runtime types: the host never reads the Type element class - it keys on type.id() and hands the
		// codec the payload object - and the mod still receives its OWN codec back below.
		@SuppressWarnings("unchecked")
		CustomPacketPayload.Type<CustomPacketPayload> erasedType =
				(CustomPacketPayload.Type<CustomPacketPayload>) (CustomPacketPayload.Type<?>) type;
		@SuppressWarnings("unchecked")
		IPayloadHandler<CustomPacketPayload> erasedHandler =
				(IPayloadHandler<CustomPacketPayload>) (IPayloadHandler<?>) handler;

		boolean releasedWindowLock = HostPayloadBridge.register(erasedType, sharedOrNew(type, codec),
				flow == PacketFlow.SERVERBOUND ? erasedHandler : null,
				flow == PacketFlow.CLIENTBOUND ? erasedHandler : null,
				protocol, flow, "1", true);

		if (releasedWindowLock) {
			// Only reachable for a registration made later than P09. Never claimed when it did not
			// happen: the sentence above is the measured normal case, this one is the exception.
			NetworkingProbe.reportOnce("payload-registration-after-window",
					"payload type " + type.id() + " was registered for " + protocol + "/" + flow
							+ " AFTER NeoForge's registration window had closed, so this module released the"
							+ " host's own static lock for the duration of the call and let NetworkRegistry.register"
							+ " perform it. The registration is the host's own, in the host's own maps; only the"
							+ " moment differs, and the channel is verified below through the public"
							+ " NetworkRegistry.getCodec. " + HostPayloadBridge.WINDOW_REASON);
		}

		NetworkingImpl.recordType(type.id(), protocol, flow, sizeLimit);

		try {
			if (NetworkRegistry.getCodec(type.id(), protocol, flow) == null) {
				throw new IllegalStateException("[Forbric] fabric-networking-api-v1: registering payload type "
						+ type.id() + " for " + protocol + "/" + flow + " did not take effect: the host's public"
						+ " NetworkRegistry.getCodec still answers null. This module refuses to let a mod believe"
						+ " its channel exists when the host cannot decode it.");
			}
		} finally {
			// A registration-time lookup is not payload traffic; do not leave its direction recorded for
			// whatever this thread does next.
			PayloadDirection.clear();
		}

		NetworkingProbe.fired("payload-type:" + protocol + "/" + flow);
		@SuppressWarnings("unchecked")
		StreamCodec<B, T> exact = (StreamCodec<B, T>) codec;
		return new CustomPacketPayload.TypeAndCodec<>(type, exact);
	}

	/**
	 * One multiplexing codec per (protocol, id); a new one is created for the first direction.
	 *
	 * <p>The cast is confined to this method and is a consequence of the mux being typed on
	 * {@code FriendlyByteBuf} while a play registry is typed on {@code RegistryFriendlyByteBuf}: every
	 * buffer the host hands a payload codec is a {@code RegistryFriendlyByteBuf}, which IS a
	 * {@code FriendlyByteBuf}, so the codec only ever downcasts back to what it was given.
	 */
	@SuppressWarnings("unchecked")
	private <T extends CustomPacketPayload> SharedIdPayloadCodec sharedOrNew(CustomPacketPayload.Type<T> type,
			StreamCodec<? super B, T> codec) {
		SharedIdPayloadCodec shared = SHARED.computeIfAbsent(key(protocol, type.id()),
				ignored -> new SharedIdPayloadCodec(type.id()));
		shared.addDirection(flow, type, (StreamCodec<? super FriendlyByteBuf, ? extends CustomPacketPayload>) codec);
		return shared;
	}

	/**
	 * A bidirectional id must be decodable in BOTH directions, or the second registration is a lie: the
	 * mod would believe it may send a payload the peer can never decode. The host's public
	 * {@code getCodec} is the reader, exactly as for the single-direction case.
	 *
	 * <p>These are not payload traffic: they are registration-time lookups, and the host's
	 * {@code getCodec} records the flow it was asked for ({@link PayloadDirection}). The record is cleared
	 * afterwards so a later codec call on this thread cannot inherit a direction from here.
	 */
	private void verifyBothDirectionsDecodable(CustomPacketPayload.Type<?> type) {
		try {
			for (PacketFlow direction : new PacketFlow[] { PacketFlow.SERVERBOUND, PacketFlow.CLIENTBOUND }) {
				if (NetworkRegistry.getCodec(type.id(), protocol, direction) == null) {
					throw new IllegalStateException("[Forbric] fabric-networking-api-v1: payload id " + type.id()
							+ " is registered in both directions but the host answers null for " + protocol + "/"
							+ direction + "; refusing to leave one direction silently undecodable.");
				}
			}
		} finally {
			PayloadDirection.clear();
		}
	}

	private static String key(ConnectionProtocol protocol, Identifier id) {
		return protocol.name() + '/' + id;
	}
}
