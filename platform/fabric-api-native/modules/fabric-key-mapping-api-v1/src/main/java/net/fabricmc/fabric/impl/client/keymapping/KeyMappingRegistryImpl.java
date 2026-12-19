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

package net.fabricmc.fabric.impl.client.keymapping;

import java.util.List;

import com.google.common.collect.Lists;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

public final class KeyMappingRegistryImpl {
	private static final List<KeyMapping> MODDED_KEY_BINDINGS = new ReferenceArrayList<>(); // ArrayList with identity based comparisons for contains/remove/indexOf etc., required for correctly handling duplicate keybinds

	private KeyMappingRegistryImpl() {
	}

	public static KeyMapping registerKeyMapping(KeyMapping binding) {
		Minecraft client = Minecraft.getInstance();
		if (client != null && client.options != null) {
			// Upstream throws here because Fabric only allows key mappings to be registered before
			// Options exists. A compatibility layer can load a mod's key-mapping class later (measured:
			// Stfu's Main.<clinit> is first reached from a GLFW focus callback after Options was built),
			// and aborting the whole client for a late key bind is not proportionate. Append to the
			// live array and keep the entry for the next process() pass instead.
			KeyMapping[] current = client.options.keyMappings;
			boolean present = false;
			for (KeyMapping existing : current) {
				if (existing == binding) {
					present = true;
					break;
				}
			}
			if (!present) {
				KeyMapping[] next = java.util.Arrays.copyOf(current, current.length + 1);
				next[current.length] = binding;
				client.options.keyMappings = next;
			}
			MODDED_KEY_BINDINGS.add(binding);
			System.out.println("[Forbric] fabric-key-mapping-api-v1 native: late key mapping "
					+ binding.getName() + " appended after Options initialisation (compatibility path)");
			return binding;
		}

		for (KeyMapping existingKeyMappings : MODDED_KEY_BINDINGS) {
			if (existingKeyMappings == binding) {
				throw new IllegalArgumentException("Attempted to register a key mapping twice: " + binding.getName());
			} else if (existingKeyMappings.getName().equals(binding.getName())) {
				throw new IllegalArgumentException("Attempted to register two key mappings with equal ID: " + binding.getName() + "!");
			}
		}

		MODDED_KEY_BINDINGS.add(binding);
		return binding;
	}

	/**
	 * Processes the keymappings array for our modded ones by first removing existing modded keymappings and readding them,
	 * we can make sure that there are no duplicates this way.
	 */
	public static KeyMapping[] process(KeyMapping[] keysAll) {
		List<KeyMapping> newKeysAll = Lists.newArrayList(keysAll);
		newKeysAll.removeAll(MODDED_KEY_BINDINGS);
		newKeysAll.addAll(MODDED_KEY_BINDINGS);
		return newKeysAll.toArray(new KeyMapping[0]);
	}
}
