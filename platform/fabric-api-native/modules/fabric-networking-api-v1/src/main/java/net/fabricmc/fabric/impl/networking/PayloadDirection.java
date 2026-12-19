package net.fabricmc.fabric.impl.networking;

import net.minecraft.network.protocol.PacketFlow;

/**
 * The direction a custom payload is travelling in, for the duration of one encode or decode.
 *
 * <h2>Why this exists, and why it is not a wire field</h2>
 * Fabric keeps <b>four</b> payload registries - serverbound/clientbound x configuration/play - so an
 * identifier may carry a different payload class in each direction, and the direction is never written
 * to the wire. {@code ServerboundCustomPayloadPacket}'s codec uses the serverbound table;
 * {@code ClientboundCustomPayloadPacket}'s uses the clientbound one. The direction is a property of the
 * <b>packet</b>, not of the payload body.
 *
 * <p>NeoForge's registry holds one codec per {@code (protocol, identifier)} and hands it to whichever of
 * the two packet codecs is running. The direction <b>is</b> known at that moment - NeoForge's patched
 * {@code CustomPacketPayload.codec(fallback, types, protocol, packetFlow)} closes over {@code packetFlow}
 * and passes it straight to {@code NetworkRegistry.getCodec(id, protocol, flow)} - it is just not passed
 * on to the returned codec. So it is recorded here, one entry per thread, immediately before the codec
 * that {@code getCodec} returned is invoked.
 *
 * <p><b>The recording point is the host's own lookup, not this module's guesswork</b>: the mixin
 * {@code NetworkRegistryPayloadFlowMixin} writes the {@code flow} argument at the HEAD of
 * {@code NetworkRegistry.getCodec}, and every host path that encodes or decodes a custom payload reaches
 * that method first ({@code CustomPacketPayload.codec}'s {@code findCodec}). The value is therefore the
 * same {@code PacketFlow} the host used to pick the codec - for a real connection, the direction of the
 * arriving (or departing) packet.
 *
 * <h2>What it is measured against</h2>
 * {@code SharedIdFramingDrive} and {@code LatePayloadUpgradeDrive} encode and decode both directions of a
 * shared identifier through the vanilla packet codecs and require each direction to come back as its own
 * class, and require the bytes after the identifier to be exactly the direction codec's own bytes - no
 * direction byte, which is Fabric's framing.
 *
 * <p>A thread with nothing recorded answers {@code null}. That is a real state (a codec driven directly,
 * outside any packet), and {@link SharedIdPayloadCodec} refuses to guess in it rather than deliver the
 * wrong class.
 */
public final class PayloadDirection {

	private static final ThreadLocal<PacketFlow> CURRENT = new ThreadLocal<>();

	private PayloadDirection() {
	}

	/** Record the direction of the payload the host is about to encode or decode on this thread. */
	public static void note(PacketFlow flow) {
		if (flow == null) {
			CURRENT.remove();
		} else {
			CURRENT.set(flow);
		}
	}

	/** The direction recorded for this thread, or {@code null} if none was. */
	public static PacketFlow current() {
		return CURRENT.get();
	}

	/**
	 * Forget the recorded direction. Called after this module's own registration-time lookups
	 * ({@code NetworkRegistry.getCodec} in the verification helpers), which are not payload traffic and
	 * must not leave a value behind for a later codec call on the same thread.
	 */
	public static void clear() {
		CURRENT.remove();
	}
}
