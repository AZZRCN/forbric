package net.fabricmc.fabric.impl.networking;

import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.Map;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;

/**
 * One host registration for an Identifier that Fabric lets carry <b>two</b> payload types, one per
 * direction, with two different codecs - with <b>Fabric's own wire framing</b>: {@code [identifier][body]},
 * no direction byte.
 *
 * <h2>The fact this class exists for (measured 2026-10-24)</h2>
 * Fabric keeps {@code PayloadTypeRegistry.serverbound*} and {@code clientbound*} as independent tables,
 * so a mod may register {@code fabric:x} twice: once with a serverbound record, once with a clientbound
 * one. NeoForge keys its registry on {@code (protocol, identifier)} only -
 * {@code NetworkRegistry.PAYLOAD_REGISTRATIONS} is
 * {@code Map<ConnectionProtocol, Map<Identifier, PayloadRegistration<?>>>} - so the second registration
 * throws {@code UnsupportedOperationException: Cannot register payload fabric:x as it is already
 * registered}. The direction is a <i>field</i> of the registration, and {@code getCodec} answers
 * {@code null} for the other direction, which the host silently turns into a {@code DiscardedPayload}
 * whose encoder writes an empty body. That is the failure this class avoids: not a crash, but a payload
 * that arrives with no bytes.
 *
 * <h2>How the direction is chosen (and what was wrong before 2026-11-23)</h2>
 * This class used to write a direction tag byte into the body of every identifier registered in both
 * directions, and to bump the channel's negotiated version to {@code 1+forbric-bidir}. Both were
 * inventions: a real Fabric peer - client or server - neither writes nor expects that byte, and measured
 * on 2026-11-23 a real Fabric client refused our server's frame with {@code custom_payload ...
 * found 1 bytes extra whilst reading} while our decoder read a byte a real Fabric server never wrote.
 * Fabric's framing has no such byte, so neither do we.
 *
 * <p>Fabric's actual rule, which this class now implements: <b>the encoder uses the codec registered for
 * the outbound direction, and the decoder uses the codec registered for the direction of the arriving
 * payload</b>. On this host that direction is available - NeoForge's payload packet codecs are per
 * direction and pass the {@code PacketFlow} to {@code NetworkRegistry.getCodec} - so it is read from
 * {@link PayloadDirection}, which the {@code NetworkRegistryPayloadFlowMixin} records at that lookup.
 * The identifier is still written by the host from {@code payload.type().id()}, so this class only ever
 * sees the body, and a single-direction identifier is byte-identical to what it was before: this class is
 * not even consulted for a direction it does not have.
 *
 * <p>The host record is still widened to {@code flow=empty} (see
 * {@link HostPayloadBridge#upgradeToBidirectional}) because that is the host's own way of saying "this
 * codec serves both directions"; that is a <b>host-side</b> shape, and it is deliberately not encoded on
 * the wire.
 *
 * <h2>Why nothing is decided once, up front</h2>
 * There is no "framed" flag any more: the decision is per call and comes from the packet being handled,
 * which is exactly how the two endpoints agree. An endpoint that registered the id in only one direction
 * decodes the other direction as the host's {@code DiscardedPayload}, which is the host's own outcome for
 * an unregistered direction and is what Fabric does with a payload whose type it has no codec for.
 */
public final class SharedIdPayloadCodec implements StreamCodec<FriendlyByteBuf, CustomPacketPayload> {

	/** The version every Fabric payload channel negotiates. There is no Forbric-specific version. */
	public static final String VERSION = "1";

	private final Identifier id;
	private final Map<PacketFlow, StreamCodec<FriendlyByteBuf, CustomPacketPayload>> byFlow =
			new LinkedHashMap<>(2);
	/**
	 * Identity, not equality: {@code CustomPacketPayload.Type} is a record whose {@code equals} is the
	 * identifier, so an equality map cannot tell the two directions apart - both types carry the SAME
	 * id by construction.
	 */
	private final Map<CustomPacketPayload.Type<?>, PacketFlow> byType = new IdentityHashMap<>(2);

	SharedIdPayloadCodec(Identifier id) {
		this.id = id;
	}

	@SuppressWarnings("unchecked")
	synchronized void addDirection(PacketFlow flow, CustomPacketPayload.Type<?> type,
			StreamCodec<? super FriendlyByteBuf, ? extends CustomPacketPayload> codec) {
		if (byFlow.containsKey(flow)) {
			throw new IllegalArgumentException("[Forbric] payload id " + id + " is already registered for "
					+ flow + "; Fabric allows one registration per (protocol, direction, id)");
		}

		byFlow.put(flow, (StreamCodec<FriendlyByteBuf, CustomPacketPayload>) codec);
		byType.put(type, flow);
	}

	synchronized int directions() {
		return byFlow.size();
	}

	@Override
	public CustomPacketPayload decode(FriendlyByteBuf buf) {
		PacketFlow flow = arrivingFlow("decode");

		if (flow == null) {
			// One direction only: the direction is not ambiguous, and nothing else was ever registered
			// for this id. Exactly the pre-existing behaviour for every single-direction id.
			return only("decode").decode(buf);
		}

		StreamCodec<FriendlyByteBuf, CustomPacketPayload> codec = codecOf(flow);

		if (codec == null) {
			// A direction this endpoint never registered. Upstream's outcome for that case is the host's
			// own DiscardedPayload: decode up to the host's cap, then let the dispatch layer drop it. The
			// cap is the host's, per direction, not invented here.
			return DiscardedPayload.codec(id, flow == PacketFlow.SERVERBOUND ? 32767 : 1048576).decode(buf);
		}

		return codec.decode(buf);
	}

	@Override
	public void encode(FriendlyByteBuf buf, CustomPacketPayload payload) {
		PacketFlow flow = arrivingFlow("encode");

		if (flow == null) {
			// No packet direction recorded (a codec driven directly). The registered Type instance is the
			// only remaining evidence of which direction this payload belongs to, so use it rather than
			// guess; for a single-direction id it is the same answer `only()` would give.
			flow = byType.get(payload.type());
		}

		if (flow == null) {
			if (byFlow.size() == 1) {
				only("encode").encode(buf, payload);
				return;
			}

			throw new IllegalArgumentException("[Forbric] payload " + payload.getClass().getName()
					+ " claims id " + id + ", which is registered in " + byFlow.size() + " directions ("
					+ byFlow.keySet() + "), and neither the payload's Type instance nor the packet direction"
					+ " identifies which one. A Type instance that is not the registered one cannot be told"
					+ " which codec to use, and encoding it anyway would let the peer decode the opposite"
					+ " direction's class.");
		}

		StreamCodec<FriendlyByteBuf, CustomPacketPayload> codec = codecOf(flow);

		if (codec == null) {
			throw new IllegalArgumentException("[Forbric] payload " + payload.getClass().getName()
					+ " is being encoded for " + flow + " but id " + id + " has no codec registered for that"
					+ " direction (registered: " + byFlow.keySet() + "). Fabric would refuse this too: the"
					+ " outbound direction selects the type.");
		}

		codec.encode(buf, payload);
	}

	/**
	 * The direction of the packet currently being handled, or {@code null} when there is only one
	 * direction registered (where the answer cannot matter) or when nothing was recorded.
	 */
	private PacketFlow arrivingFlow(String what) {
		if (byFlow.size() <= 1) {
			return null;
		}

		return PayloadDirection.current();
	}

	private StreamCodec<FriendlyByteBuf, CustomPacketPayload> only(String what) {
		if (byFlow.size() != 1) {
			throw new IllegalStateException("[Forbric] payload id " + id + " has " + byFlow.size()
					+ " directions but is being " + what + "d without a packet direction; this is a bug in the"
					+ " registration path or a codec driven outside the host's packet path, not a mod's"
					+ " mistake (the host records the direction in NetworkRegistry.getCodec)");
		}

		return byFlow.values().iterator().next();
	}

	private StreamCodec<FriendlyByteBuf, CustomPacketPayload> codecOf(PacketFlow flow) {
		synchronized (this) {
			return byFlow.get(flow);
		}
	}

	Identifier id() {
		return id;
	}
}
