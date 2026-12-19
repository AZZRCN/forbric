package net.fabricmc.fabric.impl.networking.login;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.custom.CustomQueryAnswerPayload;

/**
 * A login query response: the raw buffer a mod's client handler returned.
 *
 * <p>Installed by {@code ServerboundCustomQueryAnswerPacketMixin}. A response of
 * {@code null} is the protocol's "the client did not understand this query" signal, which the
 * host's codec already writes as an absent payload ({@code writeNullable}); this record is only
 * used when the client <b>did</b> answer.
 */
public record FriendlyByteBufLoginQueryResponse(FriendlyByteBuf data) implements CustomQueryAnswerPayload {

	@Override
	public void write(FriendlyByteBuf buf) {
		LoginQueryPayloadHelper.write(buf, data());
	}
}
