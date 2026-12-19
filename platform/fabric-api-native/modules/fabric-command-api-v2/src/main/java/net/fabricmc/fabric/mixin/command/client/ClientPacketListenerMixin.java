package net.fabricmc.fabric.mixin.command.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;

import net.fabricmc.fabric.impl.command.client.LastReceivedCommandsPacketAccessor;

/**
 * Retains the last {@code ClientboundCommandsPacket} this listener received, so
 * {@code ClientCommands.refreshCommandCompletions()} can replay it.
 *
 * <h2>The seam, measured</h2>
 * The deployed {@code ClientPacketListener.handleCommands(ClientboundCommandsPacket)} is
 * <b>public</b> ({@code javap -p}: {@code public void handleCommands(net.minecraft.network.protocol.game.ClientboundCommandsPacket);}),
 * and it rebuilds the whole client command tree — {@code this.commands = new CommandDispatcher<>(...)}
 * followed by the host's {@code ClientCommandHandler.mergeServerCommands}. It is therefore the method
 * upstream re-invokes, and this host can re-invoke it without an {@code @Invoker}. What the host does
 * not retain is the PACKET, which is where this injection comes in: upstream's
 * {@code ClientPacketListenerMixin} captures it at {@code @At("HEAD")} of the same method, and so does
 * this class.
 *
 * <h2>No initialiser on the field, deliberately</h2>
 * The field is declared WITHOUT an initialiser. This project has measured twice that a
 * {@code @Unique} <b>instance</b>-field initialiser is dropped on this host: the field is merged, its
 * initialiser is never written, and the field stays null. So {@code null} is treated as the unset
 * state — which is exactly what {@code ClientCommandInternals} tests for — instead of relying on an
 * assignment that would not run.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin implements LastReceivedCommandsPacketAccessor {
	@Unique
	private ClientboundCommandsPacket lastReceivedCommandsPacket;

	@Inject(method = "handleCommands(Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket;)V",
			at = @At("HEAD"))
	private void fabric$captureLastReceivedCommandsPacket(ClientboundCommandsPacket packet, CallbackInfo ci) {
		this.lastReceivedCommandsPacket = packet;
	}

	@Override
	public ClientboundCommandsPacket fabric_api$getLastReceivedCommandsPacket() {
		return this.lastReceivedCommandsPacket;
	}
}
