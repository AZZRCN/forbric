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

package net.fabricmc.fabric.impl.registry.sync;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.core.Registry;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;

/**
 * Adds Fabric's dynamic registries to a registry-data list the host already built, instead of
 * replacing that list — and the difference is a measured fact, not a preference.
 *
 * <h2>What upstream does, and what this host does</h2>
 *
 * <p>Upstream's {@code WorldLoaderMixin} and {@code RegistryPatchGeneratorMixin} both substitute
 * {@code DynamicRegistries.getBootstrappingRegistries()} for a vanilla static list —
 * {@code RegistryDataLoader.WORLDGEN_REGISTRIES}. And
 * {@code DynamicRegistriesImpl.BOOTSTRAPPING_REGISTRIES} <b>is</b>
 * {@code new ArrayList<>(RegistryDataLoader.WORLDGEN_REGISTRIES)} plus Fabric's own registrations,
 * so upstream's substitution is "vanilla's list, plus ours".
 *
 * <p>On this host those two call sites no longer read that static field at all; both read a NeoForge
 * hook. Measured with {@code javap -p -c} of {@code neoforge-26.2.0.88-universal.jar}:
 *
 * <pre>
 *   DataPackRegistriesHooks.&lt;clinit&gt;:
 *     14: getstatic  RegistryDataLoader.WORLDGEN_REGISTRIES
 *     17: invokespecial ArrayList.&lt;init&gt;(Ljava/util/Collection;)V
 *     20: putstatic    DATA_PACK_REGISTRIES
 *     23: getstatic    DATA_PACK_REGISTRIES
 *     26: invokestatic Collections.unmodifiableList
 *     29: putstatic    DATA_PACK_REGISTRIES_VIEW
 * </pre>
 *
 * <p>So {@code getDataPackRegistries()} returns <b>at least</b> {@code WORLDGEN_REGISTRIES} — it is
 * that list, copied, plus whatever NeoForge mods added through {@code RegisterDataPackRegistryEvent}.
 * Replacing it with Fabric's list would therefore <b>silently drop every NeoForge-registered
 * data-pack registry</b>: a strictly wrong answer, with no error anywhere. Merging gives exactly
 * upstream's intent — the host's set, plus Fabric's — on a host whose base set is larger.
 *
 * <p>The merge is by {@link RegistryDataLoader.RegistryData#key()}, so a registry named by both sides
 * appears once and the host's own entry wins; that is what makes the operation additive rather than a
 * reordering. This is recorded in {@code fabric.mod.json} as the divergence
 * {@code registry-list-merged-not-replaced}.
 */
public final class RegistryListBridge {
	private RegistryListBridge() {
	}

	/**
	 * The host's own list, then every Fabric-registered dynamic registry the host did not already name.
	 *
	 * @param host the list the host was about to use, in its own order
	 * @return a list that starts with {@code host} unchanged
	 */
	public static List<RegistryDataLoader.RegistryData<?>> hostPlusFabric(List<RegistryDataLoader.RegistryData<?>> host) {
		Set<ResourceKey<? extends Registry<?>>> seen = new HashSet<>(host.size() * 2);

		for (RegistryDataLoader.RegistryData<?> data : host) {
			seen.add(data.key());
		}

		List<RegistryDataLoader.RegistryData<?>> merged = new ArrayList<>(host);

		for (RegistryDataLoader.RegistryData<?> data : DynamicRegistriesImpl.getBootstrappingRegistries()) {
			if (seen.add(data.key())) {
				merged.add(data);
			}
		}

		return merged;
	}
}
