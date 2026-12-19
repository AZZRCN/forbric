package net.fabricmc.fabric.impl.networking.login;

import net.minecraft.network.FriendlyByteBuf;

import net.fabricmc.fabric.api.networking.v1.FriendlyByteBufs;

/**
 * Reads and writes the raw buffer a login query carries.
 *
 * <h2>Why this exists rather than the vanilla payload classes</h2>
 * The login protocol's custom-query packets carry a {@code CustomQueryPayload} /
 * {@code CustomQueryAnswerPayload}, and on the deployed host both codecs are hardwired to
 * <b>discard</b> the bytes: {@code ClientboundCustomQueryPacket.readPayload} calls
 * {@code readUnknownPayload}, which skips every readable byte and returns a
 * {@code DiscardedQueryPayload} that holds only the channel id. Measured 2026-10-26 with
 * {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar}; the same shape is in
 * {@code ServerboundCustomQueryAnswerPacket.readPayload}. A mod therefore cannot see a login
 * query's data at all unless the codec is replaced, which is what this module's
 * {@code ClientboundCustomQueryPacketMixin} and {@code ServerboundCustomQueryAnswerPacketMixin}
 * do (the same thing upstream's mixins do).
 *
 * <h2>The size bound</h2>
 * {@link #MAX_PAYLOAD_SIZE} is the host's own limit, not a number chosen here: the deployed
 * {@code readUnknownPayload} compares {@code readableBytes()} with the constant
 * {@code 1048576} and throws {@code IllegalArgumentException("Payload may not be larger than
 * 1048576 bytes")} outside it. Replacing the codec without keeping the bound would accept a
 * packet the vanilla path rejects.
 *
 * <p>The buffer a handler receives is a <b>copy</b> at reader index 0, not a slice of the
 * packet's buffer: the packet buffer is released by netty as soon as the handler returns, and a
 * mod that defers its read outside the handler would otherwise read freed memory.
 */
public final class LoginQueryPayloadHelper {

	/** The host's own limit; see the class comment for the measurement. */
	public static final int MAX_PAYLOAD_SIZE = 1_048_576;

	private LoginQueryPayloadHelper() {
	}

	/** Write {@code data}'s readable bytes into the packet buffer, as upstream's {@code PayloadHelper} does. */
	public static void write(FriendlyByteBuf packetBuf, FriendlyByteBuf data) {
		packetBuf.writeBytes(data.copy());
	}

	/**
	 * Read the rest of {@code packetBuf} as this query's data.
	 *
	 * @throws IllegalArgumentException when the remainder is larger than the host's limit, with
	 *                                  the host's own message
	 */
	public static FriendlyByteBuf read(FriendlyByteBuf packetBuf) {
		int size = packetBuf.readableBytes();

		if (size < 0 || size > MAX_PAYLOAD_SIZE) {
			throw new IllegalArgumentException("Payload may not be larger than " + MAX_PAYLOAD_SIZE + " bytes");
		}

		FriendlyByteBuf copy = FriendlyByteBufs.copy(packetBuf);
		packetBuf.skipBytes(size);
		return copy;
	}
}
