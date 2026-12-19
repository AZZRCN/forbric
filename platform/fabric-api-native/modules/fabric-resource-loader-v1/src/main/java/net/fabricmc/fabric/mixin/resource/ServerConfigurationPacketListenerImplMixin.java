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

package net.fabricmc.fabric.mixin.resource;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.packs.repository.KnownPack;

import net.fabricmc.fabric.impl.resource.pack.FabricOriginalKnownPacksGetter;

@Mixin(ServerConfigurationPacketListenerImpl.class)
public abstract class ServerConfigurationPacketListenerImplMixin extends ServerCommonPacketListenerImpl {
	public ServerConfigurationPacketListenerImplMixin(MinecraftServer server, Connection connection, CommonListenerCookie clientData) {
		super(server, connection, clientData);
	}

	/**
	 * Only use packs that were enabled at server start and are enabled now. This avoids a descync when packs have been
	 * enabled or disabled before the client joins. Since the server registry contents aren't reloaded, we don't want
	 * the client to use the new data pack data.
	 *
	 * <h2>Why this is {@code runConfiguration} and not upstream's {@code startConfiguration}</h2>
	 *
	 * <p>Upstream injects into {@code startConfiguration}. MEASURED on the deployed
	 * {@code minecraft-patched-26.2.0.88.jar}, {@code javap -p -c}: {@code startConfiguration} no longer
	 * contains a {@code SynchronizeRegistriesTask.<init>} call at all, and the host's preflight agrees -
	 * {@code FORBRIC_MIXIN_LAYOUT FATAL ... method [startConfiguration] ... matches=0 ... reason: the
	 * instruction this injector selects does not exist}. The whole construction moved, with the rest of
	 * vanilla's body, into the private {@code runConfiguration()}, which builds the
	 * {@code List<KnownPack>} at offsets 63-90 ({@code getResourceManager().listPacks().flatMap(...knownPackInfo...).toList()})
	 * and then calls {@code new SynchronizeRegistriesTask(list, registries)} at offsets 139-148.
	 *
	 * <p>This is the same shape {@code fabric-menu-api-v1} recorded: the host did not remove the call, it
	 * moved it one method along. The injection point is therefore REPRODUCED at the host's own call site
	 * rather than dropped; the argument modified and the moment it is modified are unchanged.
	 */
	@ModifyArg(method = "runConfiguration", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/config/SynchronizeRegistriesTask;<init>(Ljava/util/List;Lnet/minecraft/core/LayeredRegistryAccess;)V", ordinal = 0))
	public List<KnownPack> filterKnownPacks(List<KnownPack> currentKnownPacks) {
		return ((FabricOriginalKnownPacksGetter) this.server).fabric$getOriginalKnownPacks().stream().filter(currentKnownPacks::contains).toList();
	}
}
