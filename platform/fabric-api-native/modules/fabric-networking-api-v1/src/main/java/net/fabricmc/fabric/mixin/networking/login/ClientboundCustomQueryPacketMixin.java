package net.fabricmc.fabric.mixin.networking.login;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.custom.CustomQueryPayload;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.impl.networking.login.FriendlyByteBufLoginQueryRequestPayload;
import net.fabricmc.fabric.impl.networking.login.LoginQueryPayloadHelper;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Keeps a login query's bytes instead of letting the host discard them.
 *
 * <h2>The measurement</h2>
 * On {@code minecraft-patched-26.2.0.88.jar},
 * {@code ClientboundCustomQueryPacket.readPayload(Identifier, FriendlyByteBuf)} disassembles to a
 * single call to {@code readUnknownPayload}, which reads {@code readableBytes()}, checks it
 * against {@code 1048576}, {@code skipBytes}s it and returns a {@code DiscardedQueryPayload} that
 * holds <b>only the channel id</b>. The bytes are gone before any handler could see them, so no
 * amount of listener registration on the client could recover a query's payload. Replacing the
 * payload here is upstream's own fix — its {@code ClientboundCustomQueryPacketMixin} injects at
 * the HEAD of this same private static method and returns its own {@code FriendlyByteBuf}-backed
 * payload.
 *
 * <p>This class is in the module's common login mixin config because the packet class is common;
 * a server never decodes this packet, so applying it there is harmless.
 */
@Mixin(ClientboundCustomQueryPacket.class)
public class ClientboundCustomQueryPacketMixin {

	@Inject(method = "readPayload", at = @At("HEAD"), cancellable = true)
	private static void forbric$readPayload(Identifier id, FriendlyByteBuf buf,
			CallbackInfoReturnable<CustomQueryPayload> cir) {
		cir.setReturnValue(new FriendlyByteBufLoginQueryRequestPayload(id, LoginQueryPayloadHelper.read(buf)));
	}
}
