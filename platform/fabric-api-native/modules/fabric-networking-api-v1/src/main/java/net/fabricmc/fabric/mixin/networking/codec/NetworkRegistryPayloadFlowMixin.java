package net.fabricmc.fabric.mixin.networking.codec;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.impl.networking.PayloadDirection;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

/**
 * Records the direction of the payload the host is about to encode or decode.
 *
 * <h2>Why this exact anchor</h2>
 * {@code NetworkRegistry.getCodec(Identifier, ConnectionProtocol, PacketFlow)} is the single lookup the
 * host's custom-payload stream codec performs before it invokes a payload codec. The host's patched
 * {@code CustomPacketPayload.codec(fallback, types, protocol, packetFlow)} closes over the packet's own
 * {@code PacketFlow} and passes it here - {@code CLIENTBOUND} for
 * {@code ClientboundCustomPayloadPacket}'s codec, {@code SERVERBOUND} for
 * {@code ServerboundCustomPayloadPacket}'s - and the caller invokes
 * {@code findCodec(id).encode/decode(...)} immediately afterwards on the same thread. So writing the
 * argument here is writing the direction of the packet being handled, for both directions of travel and
 * on both sides, without inventing anything.
 *
 * <p>This is exactly how Fabric decides: the encoder uses the type registered for the outbound direction,
 * the decoder uses the type registered for the arriving payload's direction. Fabric can do it with four
 * independent tables; the host has one, so the direction is carried beside it instead of inside the
 * payload body.
 *
 * <p>{@code getCodec} has exactly one declaration on the host class (measured: one {@code getCodec}
 * member), so the bare method name is unambiguous here. The descriptor is still pinned to
 * {@code (Identifier, ConnectionProtocol, PacketFlow)} by the parameter list of this handler, which is
 * what Mixin matches against.
 *
 * <p>The same method is also called by this module's own registration-time verification
 * ({@code PayloadTypeRegistryImpl}), which is not payload traffic; those call sites clear the record
 * afterwards through {@link PayloadDirection#clear()}.
 */
@Mixin(NetworkRegistry.class)
public class NetworkRegistryPayloadFlowMixin {

	@Inject(method = "getCodec", at = @At("HEAD"))
	private static void forbric$notePayloadDirection(Identifier id, ConnectionProtocol protocol, PacketFlow flow,
			CallbackInfoReturnable<StreamCodec<? super FriendlyByteBuf, ? extends CustomPacketPayload>> cir) {
		PayloadDirection.note(flow);
	}
}
