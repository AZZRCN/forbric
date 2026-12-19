package net.fabricmc.fabric.mixin.networking.login;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.network.protocol.login.custom.CustomQueryAnswerPayload;

import net.fabricmc.fabric.impl.networking.login.FriendlyByteBufLoginQueryResponse;
import net.fabricmc.fabric.impl.networking.login.LoginQueryPayloadHelper;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Keeps a login query <b>answer</b>'s bytes instead of letting the host discard them.
 *
 * <h2>The measurement, and the absent-payload branch</h2>
 * Measured 2026-10-26 with {@code javap -p -c} on {@code minecraft-patched-26.2.0.88.jar}:
 * {@code ServerboundCustomQueryAnswerPacket.readPayload(int, FriendlyByteBuf)} is a single call
 * to {@code readUnknownPayload}, which skips every readable byte and returns the
 * {@code DiscardedQueryAnswerPayload} singleton. The packet's own {@code write} uses
 * {@code writeNullable}, i.e. the wire form is one boolean and then, when it is true, the bytes.
 * This injector therefore reads the same boolean: {@code false} means the client answered "not
 * understood", which the protocol represents as a <b>null</b> payload, and it stays null.
 *
 * <p>Upstream's {@code ServerboundCustomQueryAnswerPacketMixin} is this same injector.
 */
@Mixin(ServerboundCustomQueryAnswerPacket.class)
public class ServerboundCustomQueryAnswerPacketMixin {

	@Inject(method = "readPayload", at = @At("HEAD"), cancellable = true)
	private static void forbric$readPayload(int transactionId, FriendlyByteBuf buf,
			CallbackInfoReturnable<CustomQueryAnswerPayload> cir) {
		boolean hasPayload = buf.readBoolean();

		if (!hasPayload) {
			cir.setReturnValue(null);
			return;
		}

		cir.setReturnValue(new FriendlyByteBufLoginQueryResponse(LoginQueryPayloadHelper.read(buf)));
	}
}
