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

package net.fabricmc.fabric.impl.client.rendering;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.impl.client.rendering.hud.HudElementRegistryImpl;
import net.fabricmc.fabric.impl.client.rendering.hud.HudLayerBridge;

/**
 * This module's mechanical guard: the set of facts that are SILENT when they stop being true.
 *
 * <p>Every rule below was chosen because breaking it produces no exception, no warning and no
 * visible symptom at the moment it breaks - the module still loads, still installs, and simply does
 * nothing. That is the failure class this project refuses to ship.
 *
 * <ol>
 *   <li><b>Every {@code inject-interface} directive in the module's OWN shipped class tweaker really
 *       took effect.</b> The guard reads {@code fabric-rendering-v1.classtweaker} out of its own jar
 *       - so it cannot drift from the directives that are shipped - and requires
 *       {@code iface.isAssignableFrom(target)} on the loaded classes. Without this, a mod's
 *       {@code (FabricRenderState) renderState} cast is a plain {@code ClassCastException}, and
 *       Fabric's own mixins that declare those methods would have had nothing to override.</li>
 *   <li><b>{@code VanillaGuiLayers} still declares exactly the host layer names this bridge maps or
 *       declares unmapped.</b> A host rename would otherwise show up as a Fabric HUD element that
 *       quietly never draws.</li>
 *   <li><b>The Fabric root census is complete.</b> Every root upstream declares is accounted for by
 *       exactly one of: a mapping, the named refusal, or {@code SubtitleOverlayMixin}. A root that is
 *       in none of those is a HUD element {@code HudElementRegistry} accepts and never draws.</li>
 *   <li><b>The DebugOptions obsoletion still holds.</b> Upstream's
 *       {@code DebugOptionsScreenOptionListMixin} is deleted here because NeoForge replaced the loop
 *       it targeted. The premise is re-measured: the host facility that replaced it must still exist,
 *       and the field whose only read NeoForge deleted must still be declared.</li>
 * </ol>
 */
public final class RenderingBridgeGuard {
	private RenderingBridgeGuard() {
	}

	public static void verify() {
		verifyClassTweakerArmed();
		verifyHostLayerNames();
		verifyRootCensus();
		verifyDebugOptionsObsoletion();
	}

	/**
	 * Rule 1. The directives are read from the module's own jar rather than restated here, so this
	 * check cannot agree with a tweaker that is not the one shipped.
	 */
	private static void verifyClassTweakerArmed() {
		ClassLoader loader = RenderingBridgeGuard.class.getClassLoader();
		List<String[]> directives = new ArrayList<>();

		try (InputStream in = loader.getResourceAsStream("fabric-rendering-v1.classtweaker")) {
			if (in == null) {
				throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: this module's jar"
						+ " contains no fabric-rendering-v1.classtweaker, so there is nothing to verify"
						+ " its interface injections against. The resource is the contract; without it"
						+ " the module cannot say what it is armed with.");
			}

			try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
				String line;

				while ((line = reader.readLine()) != null) {
					String trimmed = line.trim();

					if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("classTweaker")) {
						continue;
					}

					String[] parts = trimmed.split("\\s+");

					if (parts.length < 3) {
						continue;
					}

					if (parts[0].equals("inject-interface") || parts[0].equals("transitive-inject-interface")) {
						directives.add(new String[] { parts[1], parts[2] });
					}
				}
			}
		} catch (java.io.IOException e) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: could not read this"
					+ " module's own fabric-rendering-v1.classtweaker: " + e, e);
		}

		if (directives.size() != 30) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: this module's own"
					+ " class tweaker declares " + directives.size() + " interface injection directive(s)"
					+ " and the deployed host's class tweaker support was verified against 30. A directive"
					+ " that was silently dropped is a Fabric interface that no class implements.");
		}

		List<String> broken = new ArrayList<>();

		for (String[] d : directives) {
			String targetName = d[0].replace('/', '.');
			// The tweaker may name a generic interface (FabricModel<TS;>); the erasure is the type.
			String ifaceName = d[1].replace('/', '.');
			int generic = ifaceName.indexOf('<');

			if (generic >= 0) {
				ifaceName = ifaceName.substring(0, generic);
			}

			try {
				Class<?> target = Class.forName(targetName, false, loader);
				Class<?> iface = Class.forName(ifaceName, false, loader);

				if (!iface.isAssignableFrom(target)) {
					broken.add(targetName + " does not implement " + ifaceName);
				}
			} catch (ClassNotFoundException e) {
				broken.add(targetName + " or " + ifaceName + " is not loadable: " + e.getMessage());
			}
		}

		if (!broken.isEmpty()) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: " + broken.size()
					+ " of this module's " + directives.size() + " inject-interface directive(s) did not"
					+ " take effect on the loaded classes: " + broken + ". Every Fabric API call that"
					+ " casts to one of those interfaces is a ClassCastException, and Fabric's own mixins"
					+ " declare methods that had nothing to override.");
		}

		System.out.println("[Forbric] fabric-rendering-v1 native: interface injections armed: all "
				+ directives.size() + " inject-interface directive(s) from the module's own class tweaker"
				+ " are implemented by their targets on the loaded classes");
	}

	/**
	 * Rule 2. The host layer names, read from NeoForge's own constants, must be exactly the set this
	 * bridge maps or declares unmapped.
	 */
	private static void verifyHostLayerNames() {
		Set<String> declared = new LinkedHashSet<>();
		List<String> broken = new ArrayList<>();

		for (Field f : VanillaGuiLayers.class.getFields()) {
			if (f.getType() != Identifier.class) {
				continue;
			}

			try {
				Identifier id = (Identifier) f.get(null);
				declared.add(id.getPath());
			} catch (ReflectiveOperationException e) {
				broken.add(f.getName() + ": " + e);
			}
		}

		if (!broken.isEmpty()) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: could not read"
					+ " VanillaGuiLayers' constants: " + broken);
		}

		if (declared.size() != 24) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: the deployed"
					+ " net.neoforged.neoforge.client.gui.VanillaGuiLayers declares " + declared.size()
					+ " Identifier constant(s) and this bridge was written against 24. Re-derive"
					+ " HudLayerBridge.MAPPINGS and UNMAPPED_HOST_LAYERS from the deployed class.");
		}

		Set<String> accounted = new LinkedHashSet<>();

		for (HudLayerBridge.Mapping m : HudLayerBridge.MAPPINGS) {
			accounted.add(m.hostPath());
		}

		accounted.addAll(HudLayerBridge.UNMAPPED_HOST_LAYERS.keySet());

		Set<String> missing = new LinkedHashSet<>(declared);
		missing.removeAll(accounted);
		Set<String> extra = new LinkedHashSet<>(accounted);
		extra.removeAll(declared);

		if (!missing.isEmpty() || !extra.isEmpty()) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: the host layer census"
					+ " does not match. Host layers this bridge does not account for: " + missing
					+ ". Names this bridge claims that the host does not declare: " + extra
					+ ". An unaccounted host layer is a vanilla HUD element whose Fabric root can never"
					+ " be attached to.");
		}

		System.out.println("[Forbric] fabric-rendering-v1 native: host layer census: all " + declared.size()
				+ " VanillaGuiLayers constants accounted for (" + HudLayerBridge.MAPPINGS.size()
				+ " mapped, " + HudLayerBridge.UNMAPPED_HOST_LAYERS.size() + " declared unmapped)");
	}

	/**
	 * Rule 3. Every declared Fabric root is reachable by some mechanism.
	 */
	private static void verifyRootCensus() {
		Set<Identifier> roots = HudElementRegistryImpl.ROOT_ELEMENTS.keySet();
		Map<Identifier, String> accounted = new HashMap<>();

		for (HudLayerBridge.Mapping m : HudLayerBridge.MAPPINGS) {
			accounted.put(m.fabric(), "mapped to host layer " + m.host());
		}

		accounted.put(VanillaHudElements.SPECTATOR_MENU, "REFUSED: hud-spectator-menu-root");
		accounted.put(VanillaHudElements.SUBTITLES, "driven by SubtitleOverlayMixin");

		List<String> unaccounted = new ArrayList<>();

		for (Identifier root : roots) {
			if (!accounted.containsKey(root)) {
				unaccounted.add(root.toString());
			}
		}

		if (!unaccounted.isEmpty() || accounted.size() != roots.size()) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: the Fabric HUD root"
					+ " census does not close. Roots with no mechanism: " + unaccounted + "; roots"
					+ " accounted for: " + accounted.size() + " against " + roots.size() + " declared."
					+ " A root with no mechanism is a HUD element HudElementRegistry accepts and never"
					+ " draws.");
		}

		System.out.println("[Forbric] fabric-rendering-v1 native: Fabric root census: all " + roots.size()
				+ " roots accounted for (" + HudLayerBridge.MAPPINGS.size() + " mapped, 1 refused, 1 mixin)");
	}

	/**
	 * Rule 4. The premise behind deleting upstream's {@code DebugOptionsScreenOptionListMixin}.
	 *
	 * <p>Both of upstream's injectors there aimed at code NeoForge deleted: the
	 * {@code String.contains} call inside {@code OptionList.updateSearch} occurs 0x in the patched
	 * class because the whole loop body is behind {@code if(false)} and javac folds the untaken branch
	 * away, and the field {@code OptionList.COMPARATOR} that {@code @Redirect}s
	 * {@code lambda$static$0} is written once in {@code <clinit>} and read nowhere. What replaced them
	 * is {@code ClientHooks.updateDebugScreenEntriesForSearch}, which searches the namespace OR the
	 * path (and the full id when the query contains ':') and sorts with
	 * {@code CommonHooks.CMP_BY_NAMESPACE_VANILLA_FIRST} - the same two behaviours, at the same
	 * moment, from the host.
	 */
	private static void verifyDebugOptionsObsoletion() {
		try {
			ClientHooks.class.getMethod("updateDebugScreenEntriesForSearch", String.class,
					java.util.function.Consumer.class, java.util.function.Consumer.class);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: the host facility this"
					+ " module's DebugOptions obsoletion rests on is gone."
					+ " net.neoforged.neoforge.client.ClientHooks.updateDebugScreenEntriesForSearch"
					+ "(String, Consumer, Consumer) does not exist, so NeoForge no longer replaces the"
					+ " debug-options search at all and upstream's two injectors there are not obsoleted"
					+ " - they are LOST, and the namespace matching they provided is missing.", e);
		}

		try {
			Class<?> optionList = Class.forName("net.minecraft.client.gui.screens.debug.DebugOptionsScreen$OptionList",
					false, RenderingBridgeGuard.class.getClassLoader());
			optionList.getDeclaredField("COMPARATOR");
		} catch (ClassNotFoundException | NoSuchFieldException e) {
			throw new IllegalStateException("FORBRIC-RENDERING-BRIDGE-NOT-ARMED: the deployed"
					+ " DebugOptionsScreen$OptionList no longer declares COMPARATOR, so the obsoletion"
					+ " written down for upstream's sort redirect is describing a class that has moved"
					+ " again. Re-measure it.", e);
		}
	}
}
