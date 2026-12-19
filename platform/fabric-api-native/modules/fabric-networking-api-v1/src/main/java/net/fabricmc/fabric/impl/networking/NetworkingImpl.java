package net.fabricmc.fabric.impl.networking;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.handling.IPayloadHandler;

/**
 * The module's shared state: which payload types were registered, which receivers exist, and the
 * single entry point the host calls when a payload arrives.
 *
 * <h2>Why receivers are separate from payload types here, and combined upstream</h2>
 * Fabric lets a mod register a payload <i>type</i> and a <i>receiver</i> independently and at any
 * time. NeoForge requires a handler at type-registration time. This class reconciles the two by
 * installing, as the NeoForge handler, a dispatcher that resolves the Fabric receiver at
 * <b>delivery</b> time. That is not an approximation: a Fabric receiver registered after the type
 * takes effect for every payload delivered afterwards on both platforms, and a receiver registered
 * before it likewise. The one difference is that NeoForge's own handler slot is always occupied, so
 * a payload with no Fabric receiver is delivered here and dropped with a logged divergence rather
 * than being unknown to the host 鈥?which matches Fabric, where the payload is decoded and then
 * dropped with a warning.
 */
public final class NetworkingImpl {

	/** A payload type a Fabric mod registered, and where. */
	public record RegisteredType(Identifier id, ConnectionProtocol protocol, PacketFlow flow, String sizeLimit) {
	}

	/** Global receivers, keyed by protocol + flow + channel. */
	private static final Map<String, Object> GLOBAL = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Per-listener receivers, keyed by listener identity. */
	private static final Map<Object, Map<String, Object>> PER_LISTENER =
			Collections.synchronizedMap(new IdentityHashMap<>());

	/** Every payload type registered through this module, in registration order. */
	private static final Map<String, RegisteredType> TYPES = Collections.synchronizedMap(new LinkedHashMap<>());

	private NetworkingImpl() {
	}

	// ------------------------------------------------------------------
	// Payload types
	// ------------------------------------------------------------------

	/** Record a registered payload type. */
	public static void recordType(Identifier id, ConnectionProtocol protocol, PacketFlow flow, String sizeLimit) {
		TYPES.put(key(protocol, flow, id), new RegisteredType(id, protocol, flow, sizeLimit));
	}

	/** Whether a payload type was registered for the given protocol and flow. */
	public static boolean hasType(Identifier id, ConnectionProtocol protocol, PacketFlow flow) {
		RegisteredType type = TYPES.get(key(protocol, flow, id));
		return type != null && type.protocol() == protocol && type.flow() == flow;
	}

	/** The channels registered for one protocol and flow, in registration order. */
	public static Set<Identifier> types(ConnectionProtocol protocol, PacketFlow flow) {
		Set<Identifier> out = new LinkedHashSet<>();

		synchronized (TYPES) {
			for (RegisteredType type : TYPES.values()) {
				if (type.protocol() == protocol && type.flow() == flow) {
					out.add(type.id());
				}
			}
		}

		return out;
	}

	public static List<RegisteredType> allTypes() {
		synchronized (TYPES) {
			return new ArrayList<>(TYPES.values());
		}
	}

	// ------------------------------------------------------------------
	// Receivers
	// ------------------------------------------------------------------

	private static String key(ConnectionProtocol protocol, PacketFlow flow, Identifier id) {
		return protocol.name() + '/' + flow.name() + '/' + id;
	}

	public static boolean registerGlobal(ConnectionProtocol protocol, PacketFlow flow, Identifier id, Object handler) {
		synchronized (GLOBAL) {
			Object previous = GLOBAL.put(key(protocol, flow, id), handler);
			return previous == null;
		}
	}

	public static Object unregisterGlobal(ConnectionProtocol protocol, PacketFlow flow, Identifier id) {
		synchronized (GLOBAL) {
			return GLOBAL.remove(key(protocol, flow, id));
		}
	}

	public static Set<Identifier> globalChannels(ConnectionProtocol protocol, PacketFlow flow) {
		String prefix = protocol.name() + '/' + flow.name() + '/';
		Set<Identifier> out = new LinkedHashSet<>();

		synchronized (GLOBAL) {
			for (String k : GLOBAL.keySet()) {
				if (k.startsWith(prefix)) {
					out.add(Identifier.parse(k.substring(prefix.length())));
				}
			}
		}

		return out;
	}

	public static boolean registerFor(Object listener, ConnectionProtocol protocol, PacketFlow flow, Identifier id,
			Object handler) {
		synchronized (PER_LISTENER) {
			return PER_LISTENER.computeIfAbsent(listener, k -> Collections.synchronizedMap(new LinkedHashMap<>()))
					.put(key(protocol, flow, id), handler) == null;
		}
	}

	public static Object unregisterFor(Object listener, ConnectionProtocol protocol, PacketFlow flow, Identifier id) {
		synchronized (PER_LISTENER) {
			Map<String, Object> map = PER_LISTENER.get(listener);
			return map == null ? null : map.remove(key(protocol, flow, id));
		}
	}

	/** The receiver for a channel: the per-listener one first, then the global one. */
	private static Object receiverFor(Object listener, ConnectionProtocol protocol, PacketFlow flow, Identifier id) {
		if (listener != null) {
			synchronized (PER_LISTENER) {
				Map<String, Object> map = PER_LISTENER.get(listener);

				if (map != null) {
					Object handler = map.get(key(protocol, flow, id));

					if (handler != null) {
						return handler;
					}
				}
			}
		}

		synchronized (GLOBAL) {
			return GLOBAL.get(key(protocol, flow, id));
		}
	}

	// ------------------------------------------------------------------
	// Dispatch
	// ------------------------------------------------------------------

	/**
	 * The NeoForge handler installed for one direction of one protocol.
	 *
	 * <p>A single object per (protocol, flow) pair, so that the host's per-payload handler slot holds
	 * the module's dispatcher rather than a snapshot of whatever was registered at type-registration
	 * time.
	 */
	public static <T extends CustomPacketPayload> IPayloadHandler<T> handler(ConnectionProtocol protocol,
			PacketFlow flow) {
		return (payload, context) -> dispatch(protocol, flow, payload, context);
	}

	private static void dispatch(ConnectionProtocol protocol, PacketFlow flow, CustomPacketPayload payload,
			IPayloadContext context) {
		Identifier id = payload.type().id();
		Object listener = context.listener();
		Object handler = receiverFor(listener, protocol, flow, id);

		if (handler == null) {
			// Fabric's own behaviour for a payload whose type is known but for which nothing is
			// registered is to log and drop. Reported once per channel, not once per payload.
			NetworkingProbe.reportOnce("unhandled-payload:" + id,
					"payload " + id + " arrived from the host with no Fabric receiver registered for it"
							+ " (protocol=" + protocol + " flow=" + flow + "). It is dropped, which is what Fabric"
							+ " does for a payload whose type is registered but whose channel has no receiver on"
							+ " this side.");
			return;
		}

		NetworkingProbe.fired("payload:" + protocol + "/" + flow + "/" + id);

		switch (flow) {
		case SERVERBOUND -> ServerSideDispatch.serverbound(protocol, payload, handler, context);
		case CLIENTBOUND -> ClientSideDispatch.clientbound(protocol, payload, handler, context);
		}
	}

	/**
	 * Writes a payload, or drops it when the HOST refuses because the peer never negotiated the
	 * channel.
	 *
	 * <p>Fabric's own send() does not check the peer: it writes the payload, and a receiver that
	 * does not know the id discards it. NeoForge's {@code NetworkRegistry.checkPacket} refuses to
	 * put an unnegotiated payload on the wire at all, and its exception propagates out of a mod's
	 * join listener - measured 2026-12-04: a vanilla client's join aborted inside
	 * {@code PlayerList.placeNewPlayer} and the server kicked with "Invalid player data". A peer
	 * that never negotiated a channel is a legitimate VANILLA client, not a programming error.
	 *
	 * <p>So the host's refusal is turned into the same observable outcome Fabric produces with that
	 * peer: the payload does not arrive, and the caller continues. Nothing about this is per-mod:
	 * the rule is "a payload the peer cannot receive is not an error".
	 */
	public static void sendOrDrop(Runnable send, Identifier id, String peerKind) {
		try {
			send.run();
		} catch (UnsupportedOperationException refused) {
			NetworkingProbe.reportOnce("send-unnegotiated:" + id,
					"host refused to send payload " + id + " to the " + peerKind
							+ " because no channel was negotiated with it. Fabric writes the payload and a"
							+ " receiver that does not know the id discards it; this module drops it instead"
							+ " of aborting the caller, so the observable effect (no payload arrives) is the"
							+ " same. The first occurrence is reported here, not hidden.");
		}
	}

	// ------------------------------------------------------------------
	// Queries
	// ------------------------------------------------------------------

	/**
	 * The channels this side may send to the peer of {@code listener}.
	 *
	 * <p>Derived from the host's negotiated channel set: only channels this module registered a
	 * payload type for <b>and</b> that the host reports the peer as having are included. Reported as
	 * a divergence once, because the derivation is this module's, not the host's.
	 */
	public static Set<Identifier> sendable(Object listener, ConnectionProtocol protocol, PacketFlow flow) {
		NetworkingProbe.reportOnce("query:sendable",
				"getSendable/canSend are derived from NeoForge's negotiated channel set"
						+ " (NetworkRegistry.hasChannel) rather than from a Fabric channel advertisement. Both"
						+ " answers are a subset of the module's registered payload types, so a channel that is"
						+ " registered here and negotiated with the peer appears in both; a channel the peer"
						+ " advertised without a local payload type does not.");

		Set<Identifier> out = new LinkedHashSet<>();

		for (Identifier id : types(protocol, flow)) {
			if (hasChannel(listener, id)) {
				out.add(id);
			}
		}

		return out;
	}

	/** The channels the peer of {@code listener} may send to this side. */
	public static Set<Identifier> received(Object listener, ConnectionProtocol protocol, PacketFlow oppositeFlow) {
		NetworkingProbe.reportOnce("query:received",
				"getReceived is derived from NeoForge's negotiated channel set (NetworkRegistry.hasChannel)"
						+ " intersected with the module's own registered payload types in the opposite direction,"
						+ " rather than from a Fabric channel advertisement. A peer channel that this side has no"
						+ " payload type for is not reported.");

		Set<Identifier> out = new LinkedHashSet<>();

		for (Identifier id : types(protocol, oppositeFlow)) {
			if (hasChannel(listener, id)) {
				out.add(id);
			}
		}

		return out;
	}

	private static boolean hasChannel(Object listener, Identifier id) {
		if (listener instanceof net.neoforged.neoforge.common.extensions.ICommonPacketListener common) {
			return common.hasChannel(id);
		}

		return false;
	}
}
