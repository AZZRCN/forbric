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

import java.util.stream.Stream;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.data.registries.RegistryPatchGenerator;
import net.minecraft.resources.RegistryDataLoader;

import net.fabricmc.fabric.impl.registry.sync.RegistryListBridge;

/**
 * Includes Fabric's bootstrapping dynamic registries in the registry patch this class builds.
 *
 * <h2>What moved, measured</h2>
 *
 * <p>Upstream redirects the {@code GETSTATIC} of
 * {@code RegistryDataLoader.WORLDGEN_REGISTRIES} inside {@code lambda$createLookup$0}. MixinScope
 * reports that selector as {@code LOST} against the deployed jar, and the reason is visible in
 * {@code javap -p -c}: at offset 15 the deployed lambda calls
 * {@code DataPackRegistriesHooks.getDataPackRegistriesWithDimensions()}, replacing both the
 * {@code WORLDGEN_REGISTRIES} read and the {@code DIMENSION_REGISTRIES} read with one NeoForge hook
 * (that hook's own body is {@code DATA_PACK_REGISTRIES_VIEW.stream() concat
 * RegistryDataLoader.DIMENSION_REGISTRIES.stream()}). There is no {@code WORLDGEN_REGISTRIES}
 * {@code GETSTATIC} left in the method to redirect.
 *
 * <p>The substitute names the call that replaced it, and merges rather than replaces — see
 * {@link RegistryListBridge} for the measurement that makes replacing wrong here.
 */
@Mixin(RegistryPatchGenerator.class)
class RegistryPatchGeneratorMixin {
	@Redirect(at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/registries/DataPackRegistriesHooks;getDataPackRegistriesWithDimensions()Ljava/util/stream/Stream;"), method = "lambda$createLookup$0")
	private static Stream<RegistryDataLoader.RegistryData<?>> getDynamicRegistries() {
		// Register cloners for all bootstrapping registries (including modded ones).
		return RegistryListBridge.hostPlusFabric(
				net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistriesWithDimensions().toList()).stream();
	}
}
