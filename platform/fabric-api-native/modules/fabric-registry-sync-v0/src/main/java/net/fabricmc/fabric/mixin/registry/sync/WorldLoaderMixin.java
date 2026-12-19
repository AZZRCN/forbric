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

package net.fabricmc.fabric.mixin.registry.sync;

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.server.WorldLoader;

import net.fabricmc.fabric.impl.registry.sync.RegistryListBridge;

/**
 * Implements dynamic registry loading: the registry list the world loader hands the registry data
 * loader also carries Fabric's registered dynamic registries.
 *
 * <h2>What moved, measured</h2>
 *
 * <p>Upstream's selector names the <b>four-argument</b>
 * {@code RegistryDataLoader.load(ResourceManager, List, List, Executor)}; the deployed call at
 * {@code WorldLoader.lambda$load$0} offset 59 is the <b>five-argument</b> overload, whose last
 * parameter is {@code List<Registry.PendingTags<?>>} — {@code javap -p -c} of the deployed jar, and
 * MixinScope reports upstream's selector {@code LOST}. {@code index = 2} still names the same
 * parameter (the registry-data list) in both overloads, and {@code method}, {@code ordinal} and the
 * {@code allow = 1} upper bound are upstream's, so this is a descriptor retarget and nothing else.
 *
 * <p>The other call to the same overload lives in {@code lambda$load$1} — the dimension layer, whose
 * index 2 is {@code RegistryDataLoader.DIMENSION_REGISTRIES}. Upstream pinned
 * {@code lambda$load$0}; so does this, so the dimension layer's list is untouched.
 *
 * <p>The handler merges instead of replacing, for the measured reason in {@link RegistryListBridge}:
 * the list at that index is {@code DataPackRegistriesHooks.getDataPackRegistries()}, which starts as
 * a copy of {@code WORLDGEN_REGISTRIES} and then takes NeoForge's own data-pack registrations.
 */
@Mixin(WorldLoader.class)
abstract class WorldLoaderMixin {
	@ModifyArg(method = "lambda$load$0", at = @At(value = "INVOKE", target = "Lnet/minecraft/resources/RegistryDataLoader;load(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/List;)Ljava/util/concurrent/CompletableFuture;", ordinal = 0), index = 2, allow = 1)
	private static List<RegistryDataLoader.RegistryData<?>> modifyLoadedEntries(List<RegistryDataLoader.RegistryData<?>> entries) {
		return RegistryListBridge.hostPlusFabric(entries);
	}
}
