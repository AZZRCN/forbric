/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.mixin.menu;

import java.util.OptionalInt;
import java.util.function.Consumer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.authlib.GameProfile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.Level;

import net.fabricmc.fabric.api.menu.v1.ExtendedMenuProvider;
import net.fabricmc.fabric.api.menu.v1.ExtendedMenuType;
import net.fabricmc.fabric.impl.menu.Networking;
import net.fabricmc.fabric.impl.menu.PlayerAccessor;
import net.fabricmc.fabric.impl.menu.SimpleMenuProviderAccessor;

/**
 * The server half of {@code fabric-menu-api-v1}: the two things that only happen inside
 * {@code ServerPlayer.openMenu}.
 *
 * <h2>What the deployed host did to upstream's three injectors</h2>
 *
 * <p>Upstream has three injectors, all three on
 * {@code openMenu(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;}. The deployed method
 * is a ten-byte forwarder that passes a <b>null</b> data writer:
 * <pre>
 *   public OptionalInt openMenu(MenuProvider):
 *     0: aload_0
 *     1: aload_1
 *     2: aconst_null
 *     3: checkcast     java/util/function/Consumer
 *     6: invokevirtual openMenu(MenuProvider, Consumer)
 *     9: areturn
 * </pre>
 * so all three are <b>lost</b> — and this module's answer is:
 *
 * <table>
 *   <caption>upstream injector → deployed host → verdict</caption>
 *   <tr><th>upstream</th><th>deployed</th><th>verdict</th></tr>
 *   <tr>
 *     <td>{@code @Redirect ServerPlayer.closeContainer()} in {@code openMenu(MenuProvider)}</td>
 *     <td>the two-argument method asks
 *         {@code MenuProvider.shouldTriggerClientSideContainerClosingOnOpen()} and then chooses
 *         {@code closeContainer()} or {@code doCloseContainer()} itself (offsets 8-38)</td>
 *     <td><b>obsoleted</b> — the host already asks the question at the same moment, and
 *         {@code MenuProviderMixin} makes it ask Fabric's {@code shouldCloseCurrentScreen()}
 *         instead. Retargeting the redirect would have asked the same question twice.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code @Inject ServerGamePacketListenerImpl.send(Packet)} — capture the created menu</td>
 *     <td>same call site, one overload up</td>
 *     <td><b>reproduced</b>, as an {@code @Inject} at the RETURN of the two-argument method</td>
 *   </tr>
 *   <tr>
 *     <td>{@code @Redirect ServerGamePacketListenerImpl.send(Packet)} — replace the open packet</td>
 *     <td>the two-argument method sends an
 *         {@code AdvancedOpenScreenPayload} when the data writer produced bytes and a
 *         {@code ClientboundOpenScreenPacket} otherwise (offsets 107-171)</td>
 *     <td><b>reproduced</b>, as a {@code @Redirect} on the plain-packet send</td>
 *   </tr>
 * </table>
 *
 * <h2>Why the RETURN injector replaces the "capture the menu" one</h2>
 *
 * <p>Upstream captures the menu at the {@code send} call so the {@code @Redirect} beside it can
 * read {@code containerMenu} and {@code containerCounter}. At the RETURN of the two-argument method
 * both are <b>already set</b> — {@code containerMenu} at offset 181, the return value built from
 * {@code containerCounter} at offset 205 — so sending Fabric's payload there is the same moment
 * upstream chose, one instruction later. It is also the only placement that cannot disturb the
 * host: the injector is declared non-cancellable, so it can never leave the host's own bookkeeping
 * half-done.
 *
 * <p>All three of upstream's conditions are kept, in upstream's order, including the third — a
 * factory that is an {@code ExtendedMenuProvider} while the menu's type is not an
 * {@code ExtendedMenuType} still <b>throws</b>, because that is an inconsistent pair the mod
 * created and a silent success there would render the wrong screen without saying so.
 */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin extends Player {
	@Shadow
	private int containerCounter;

	private ServerPlayerMixin(Level level, GameProfile gameProfile) {
		super(level, gameProfile);
	}

	/**
	 * Upstream's {@code fabric_storeOpenedMenu}, at the RETURN of the method the host actually runs.
	 *
	 * <p>Installed at {@code RETURN} of
	 * {@code openMenu(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)Ljava/util/OptionalInt;}
	 * — the overload the deployed one-argument method forwards to.
	 *
	 * <h2>Why the menu is read from a {@code @Share} rather than from a shadow field</h2>
	 *
	 * <p>Upstream shadows {@code Player.containerMenu}, and that does not work on this host:
	 * {@code @Shadow} locates a member in the <b>target class</b>, and {@code containerMenu} is
	 * declared by {@code Player}, which {@code ServerPlayer} extends. The first attempt at this
	 * module failed loudly with
	 * {@code @Shadow field containerMenu was not located in the target class ServerPlayer}, which is
	 * the host refusing to guess. The value is read from the enclosing method's own local instead,
	 * through MixinExtras' {@code @Share}, so nothing about the shadow has to be assumed at all.
	 */
	@Inject(method = "openMenu(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)Ljava/util/OptionalInt;", at = @At("RETURN"))
	private void fabric_storeOpenedMenu(MenuProvider factory, Consumer<RegistryFriendlyByteBuf> dataWriter, CallbackInfoReturnable<OptionalInt> info) {
		boolean extendedToProvider = isExtendedProvider(factory);
		if (!extendedToProvider && containerMenu().getType() instanceof ExtendedMenuType<?, ?>) {
			Identifier id = BuiltInRegistries.MENU.getKey(containerMenu().getType());
			throw new IllegalArgumentException("[Fabric] Extended menu " + id + " must be opened with an ExtendedMenuProvider!");
		}

		if (!extendedToProvider) {
			return;
		}

		// The host's own open packet has already been sent from this method, so an extended menu
		// would reach the client as a plain screen. Fabric's payload follows it, and the
		// @WrapOperation above takes the plain packet away, so the client sees exactly one open.
		ExtendedMenuProvider<?> extendedFactory = factory instanceof ExtendedMenuProvider<?> direct
				? direct
				: (ExtendedMenuProvider<?>) SimpleMenuProviderAccessor.menuConstructorOf(factory);
		sendFabricOpenPacket(extendedFactory);
	}

	/**
	 * Sends the {@code fabric-menu-api-v1:open_screen} payload for an extended provider, through the
	 * module's own {@link Networking#sendOpenPacket}.
	 *
	 * <p>Upstream inlined this through {@code @Redirect}; the conditions below are upstream's, and
	 * the "non-extended menu must not be opened with an ExtendedMenuProvider" case is upstream's
	 * throw at upstream's moment — after the host has created and installed the menu, which is where
	 * upstream also raised it.
	 *
	 * <p>The container id is {@code containerCounter}, read at the RETURN of the method that owns
	 * it: the same field the host builds its own packet from at offset 121 and the same field its
	 * return value is built from at offset 206, with no instruction between them that could change
	 * it. That is why reading the field here is safe, and why the accurate statement is "the same
	 * number, from the same field, at a moment when nothing can have changed it" rather than
	 * "recovered from {@code info.getReturnValue()}" — the injector's parameters do not include that
	 * value and this module does not pretend otherwise.
	 */
	@Unique
	private void sendFabricOpenPacket(ExtendedMenuProvider<?> extendedFactory) {
		AbstractContainerMenu handler = containerMenu();

		if (!(handler.getType() instanceof ExtendedMenuType<?, ?>)) {
			Identifier id = BuiltInRegistries.MENU.getKey(handler.getType());
			throw new IllegalArgumentException("[Fabric] Non-extended menu " + id + " must not be opened with an ExtendedMenuProvider!");
		}

		Networking.sendOpenPacket((ServerPlayer) (Object) this, extendedFactory, handler, containerCounter);
	}

	/**
	 * The player's open menu, read through an accessor rather than a shadow.
	 *
	 * <p>{@code containerMenu} lives on {@code Player}, so a {@code @Shadow} in a
	 * {@code ServerPlayer} mixin cannot find it (measured: the first version of this module failed
	 * the launch with exactly that message). An {@code @Accessor} is Mixin's own instrument for
	 * reading a member that may be inherited: it generates the field read against the owner it
	 * finds. {@link PlayerAccessor} applies the accessor to {@code Player} itself, so the accessor
	 * exists on every {@code ServerPlayer} and the cast below cannot fail.
	 */
	@Unique
	private AbstractContainerMenu containerMenu() {
		return ((PlayerAccessor) (Object) this).forbric_getContainerMenu();
	}

	/**
	 * Upstream's {@code fabric_replaceVanillaScreenPacket}, expressed as a {@code @WrapOperation} on
	 * the host's own send.
	 *
	 * <h2>Why a wrap and not the redirect upstream wrote</h2>
	 *
	 * <p>The deployed two-argument method contains <b>two</b> {@code INVOKE}s whose target is
	 * {@code ServerGamePacketListenerImpl.send(Lnet/minecraft/network/protocol/Packet;)V} — one at
	 * offset 140 for the host's {@code AdvancedOpenScreenPayload} branch and one at offset 171 for the
	 * plain {@code ClientboundOpenScreenPacket} branch. Upstream's selector
	 * ({@code target = "...;send(...)V"}) would therefore resolve twice, and Mixin's answer to an
	 * ambiguous selector is not a failure: it injects at every match, so a redirect written that way
	 * would run its body twice per call. A {@code @WrapOperation} with
	 * {@code require = 1} is used instead, and the decision is made on the <b>runtime type</b> of the
	 * packet the host is about to send — which is the only fact that distinguishes the two branches
	 * and is not a property of the selector at all.
	 *
	 * <h2>What is dropped, and what is not</h2>
	 *
	 * <ul>
	 *   <li>A plain {@code ClientboundOpenScreenPacket} for an extended provider: <b>dropped</b>. The
	 *       client's handler for it calls {@code MenuType.create(int, Inventory)} — the method
	 *       {@code ExtendedMenuType} overrides to throw — so leaving it on the wire would be a
	 *       client-side exception for a menu that is behaving exactly as designed.</li>
	 *   <li>A {@code ClientboundCustomPayloadPacket} carrying <b>this module's</b>
	 *       {@code OpenScreenPayload}, for an extended provider: <b>dropped</b>, because the RETURN
	 *       injector below sends it. Without this the payload would be sent twice.</li>
	 *   <li>The host's {@code AdvancedOpenScreenPayload}: <b>passed through</b>. That packet exists
	 *       because the <b>host</b> gave a mod a way to write custom opening data, and a mod that used
	 *       the host's facility is entitled to the host's packet; deciding otherwise here would be
	 *       this module overruling a mod that never asked it to.</li>
	 *   <li>Anything else, and every plain menu's packet: <b>passed through</b> unchanged.</li>
	 * </ul>
	 */
	@WrapOperation(method = "openMenu(Lnet/minecraft/world/MenuProvider;Ljava/util/function/Consumer;)Ljava/util/OptionalInt;", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;send(Lnet/minecraft/network/protocol/Packet;)V"), require = 1)
	private void fabric_replaceVanillaScreenPacket(ServerGamePacketListenerImpl networkHandler, Packet<?> packet, Operation<Void> original, @Local(argsOnly = true) MenuProvider factory) {
		if (isExtendedProvider(factory) && isPlainScreenPacket(packet)) {
			// Sent by the RETURN injector instead, after the host has finished installing the menu.
			return;
		}

		original.call(networkHandler, packet);
	}

	/** Whether the host is about to tell the client to open a screen, for a menu Fabric must build. */
	@Unique
	private static boolean isPlainScreenPacket(Packet<?> packet) {
		if (packet instanceof ClientboundOpenScreenPacket) {
			return true;
		}

		return packet instanceof ClientboundCustomPayloadPacket custom
				&& custom.payload() instanceof Networking.OpenScreenPayload<?>;
	}

	/** Upstream's own unwrapping: a {@code SimpleMenuProvider} standing in for an extended factory. */
	@Unique
	private static boolean isExtendedProvider(MenuProvider factory) {
		return factory instanceof ExtendedMenuProvider
				|| (factory instanceof SimpleMenuProvider
						&& SimpleMenuProviderAccessor.menuConstructorOf(factory) instanceof ExtendedMenuProvider);
	}
}
