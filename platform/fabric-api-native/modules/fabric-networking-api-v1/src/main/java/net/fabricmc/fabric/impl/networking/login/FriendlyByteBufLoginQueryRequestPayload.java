package net.fabricmc.fabric.impl.networking.login;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.custom.CustomQueryPayload;
import net.minecraft.resources.Identifier;

/**
 * A login query request: a channel id plus the raw buffer the mod asked to send.
 *
 * <p>The exact shape upstream's {@code FriendlyByteBufLoginQueryRequestPayload} has. The class
 * is installed into every decoded {@code ClientboundCustomQueryPacket} by
 * {@code ClientboundCustomQueryPacketMixin}, which is the only way the data survives the host's
 * discarding codec (see {@link LoginQueryPayloadHelper}).
 */
public record FriendlyByteBufLoginQueryRequestPayload(Identifier id, FriendlyByteBuf data) implements CustomQueryPayload {

	@Override
	public void write(FriendlyByteBuf buf) {
		LoginQueryPayloadHelper.write(buf, data());
	}
}
