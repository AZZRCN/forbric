package net.fabricmc.fabric.mixin.networking.channel.client;

import java.util.List;
import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import net.fabricmc.fabric.api.client.networking.v1.ServerboundConfigurationChannelEvents;
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.ClientboundConfigurationChannelEvents;
import net.fabricmc.fabric.api.networking.v1.ClientboundPlayChannelEvents;
import net.fabricmc.fabric.impl.networking.PacketSenderImpl;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

/**
 * Fires all four channel-list events from the one place the host replaces a connection's channel set.
 *
 * <h2>Why one mixin covers six constants</h2>
 * {@code javap} shows both sides route the vanilla {@code minecraft:register}/{@code minecraft:unregister}
 * payloads through the same two public static methods:
 *
 * <pre>
 *   ServerCommonPacketListenerImpl  -> NetworkRegistry.onMinecraftRegister / onMinecraftUnregister
 *   ClientCommonPacketListenerImpl  -> the same two
 * </pre>
 *
 * so the direction and the phase are both decidable from the listener the connection currently has, and
 * nothing else needs hooking. The dispatch therefore reads:
 *
 * <table>
 *   <tr><th>listener</th><th>event fired</th></tr>
 *   <tr><td>{@code ServerGamePacketListenerImpl}</td><td>{@code ClientboundPlayChannelEvents}</td></tr>
 *   <tr><td>{@code ServerConfigurationPacketListenerImpl}</td>
 *       <td>{@code ClientboundConfigurationChannelEvents}</td></tr>
 *   <tr><td>{@code ClientPacketListener}</td><td>{@code ServerboundPlayChannelEvents}</td></tr>
 *   <tr><td>{@code ClientConfigurationPacketListenerImpl}</td>
 *       <td>{@code ServerboundConfigurationChannelEvents}</td></tr>
 * </table>
 *
 * <h2>What it deliberately does not do</h2>
 * It fires nothing for any other listener (login, handshake, a connection with no listener yet). Handing a
 * listener an event whose handler cannot be used would be worse than not firing: a mod would read a channel
 * set that does not belong to the phase it thinks it is in.
 */
@Mixin(NetworkRegistry.class)
public class NetworkRegistryChannelEventsMixin {

    @Inject(method = "onMinecraftRegister", at = @At("TAIL"))
    private static void forbric$fireRegister(Connection connection, Set<Identifier> channels, CallbackInfo ci) {
        dispatch(connection, channels, true);
    }

    @Inject(method = "onMinecraftUnregister", at = @At("TAIL"))
    private static void forbric$fireUnregister(Connection connection, Set<Identifier> channels, CallbackInfo ci) {
        dispatch(connection, channels, false);
    }

    private static void dispatch(Connection connection, Set<Identifier> channels, boolean register) {
        if (connection == null || channels == null || channels.isEmpty()) {
            return;
        }

        List<Identifier> list = List.copyOf(channels);
        PacketListener listener = connection.getPacketListener();

        if (listener instanceof ServerGamePacketListenerImpl play) {
            net.fabricmc.fabric.impl.networking.ChannelEventDispatchLog.dispatched("play-server");
            PacketSenderImpl sender = new PacketSenderImpl(connection, true);
            MinecraftServer server = ((ServerCommonPacketListenerImpl) play).server;

            if (register) {
                ClientboundPlayChannelEvents.REGISTER.invoker().onChannelRegister(play, sender, server, list);
            } else {
                ClientboundPlayChannelEvents.UNREGISTER.invoker().onChannelUnregister(play, sender, server, list);
            }

            return;
        }

        if (listener instanceof ServerConfigurationPacketListenerImpl configuration) {
            net.fabricmc.fabric.impl.networking.ChannelEventDispatchLog.dispatched("config-server");
            PacketSenderImpl sender = new PacketSenderImpl(connection, true);
            MinecraftServer server = ((ServerCommonPacketListenerImpl) configuration).server;

            if (register) {
                ClientboundConfigurationChannelEvents.REGISTER.invoker()
                        .onChannelRegister(configuration, sender, server, list);
            } else {
                ClientboundConfigurationChannelEvents.UNREGISTER.invoker()
                        .onChannelUnregister(configuration, sender, server, list);
            }

            return;
        }

        if (listener instanceof ClientPacketListener play) {
            net.fabricmc.fabric.impl.networking.ChannelEventDispatchLog.dispatched("play-client");
            PacketSenderImpl sender = new PacketSenderImpl(connection, false);

            if (register) {
                ServerboundPlayChannelEvents.REGISTER.invoker()
                        .onChannelRegister(play, sender, Minecraft.getInstance(), list);
            } else {
                ServerboundPlayChannelEvents.UNREGISTER.invoker()
                        .onChannelUnregister(play, sender, Minecraft.getInstance(), list);
            }

            return;
        }

        if (listener instanceof ClientConfigurationPacketListenerImpl configuration) {
            net.fabricmc.fabric.impl.networking.ChannelEventDispatchLog.dispatched("config-client");
            PacketSenderImpl sender = new PacketSenderImpl(connection, false);

            if (register) {
                ServerboundConfigurationChannelEvents.REGISTER.invoker()
                        .onChannelRegister(configuration, sender, Minecraft.getInstance(), list);
            } else {
                ServerboundConfigurationChannelEvents.UNREGISTER.invoker()
                        .onChannelUnregister(configuration, sender, Minecraft.getInstance(), list);
            }
        }
    }
}