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

package net.fabricmc.fabric.impl.menu.client;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.MenuAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MenuType;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.menu.v1.ExtendedMenuType;
import net.fabricmc.fabric.impl.menu.NativeBootstrap;
import net.fabricmc.fabric.impl.menu.Networking;

/**
 * Upstream's own client entrypoint, transcribed with the two edits below and otherwise character
 * for character. It installs the receiver for
 * {@code fabric-menu-api-v1:open_screen} and, on delivery, builds the screen from the
 * {@code ExtendedMenuType} and the data the server sent.
 *
 * <h2>The edits, each with its reason</h2>
 *
 * <ol>
 *   <li>{@code MenuScreens.getConstructor(MenuType)} is <b>private</b> in the deployed jar, so it is
 *       unreachable from this class. It is replaced by the host's public
 *       {@code MenuScreens.getScreenFactory(MenuType)}, which returns
 *       {@code Optional<ScreenConstructor<T, ?>>} and is the <b>same lookup</b> — the deployed
 *       {@code getScreenFactory} reads the same {@code SCREENS} map through the same private
 *       {@code getConstructor} and only changes what happens on a miss: it logs
 *       "Failed to create screen for menu type: {}" itself. Upstream's own miss path is
 *       {@code LOGGER.warn("Screen not registered for menu {}!", typeId)}, which is kept, so the two
 *       together are the same two facts upstream reported.</li>
 *   <li>{@link NativeBootstrap#reportClientReceiver()} is called after the receiver is installed so
 *       that the client half's arming is a printed fact rather than an assumption. The module's
 *       install guard checks the same thing at the client entrypoint, and the harness requires the
 *       line.</li>
 * </ol>
 *
 * <p>The {@code MenuScreen} is configured with the {@code ExtendedMenuType}'s own
 * {@code create(containerId, inventory, data)} — the method that is the whole reason this module
 * exists — and the resulting screen's menu is installed as the player's
 * {@code containerMenu}, which is upstream's own sequence.
 */
@Environment(EnvType.CLIENT)
public final class ClientNetworking implements ClientModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-menu-api-v1/client");

	@Override
	public void onInitializeClient() {
		ClientPlayNetworking.registerGlobalReceiver(Networking.OpenScreenPayload.ID, (payload, context) -> {
			this.openScreen(payload);
		});

		NativeBootstrap.reportClientReceiver();
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	private <D> void openScreen(Networking.OpenScreenPayload<D> payload) {
		Identifier typeId = payload.identifier();
		int syncId = payload.containerId();
		Component title = payload.title();

		MenuType<?> type = BuiltInRegistries.MENU.getValue(typeId);

		if (type == null || payload.data() == null) {
			LOGGER.warn("Unknown menu ID: {}", typeId);
			return;
		}

		if (!(type instanceof ExtendedMenuType)) {
			LOGGER.warn("Received extended opening packet for non-extended menu {}", typeId);
			return;
		}

		// Raw on purpose. The host's getScreenFactory is typed
		// <T extends AbstractContainerMenu> Optional<ScreenConstructor<T, ?>> and is called here with
		// a MenuType<?> whose type argument is a wildcard, so the capture cannot be named. The raw
		// Optional is the same object the host returned; nothing about the lookup changes.
		@SuppressWarnings("rawtypes")
		Optional screenFactory = MenuScreens.getScreenFactory(type);

		if (screenFactory.isPresent()) {
			Minecraft client = Minecraft.getInstance();
			Player player = client.player;

			@SuppressWarnings("rawtypes")
			MenuScreens.ScreenConstructor constructor =
					(MenuScreens.ScreenConstructor) screenFactory.get();

			Screen screen = constructor.create(
					((ExtendedMenuType<?, D>) type).create(syncId, player.getInventory(), payload.data()),
					player.getInventory(),
					title
			);

			player.containerMenu = ((MenuAccess<?>) screen).getMenu();
			client.gui.setScreen(screen);
		} else {
			LOGGER.warn("Screen not registered for menu {}!", typeId);
		}
	}
}
