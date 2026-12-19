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

package net.fabricmc.fabric.impl.resource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackSelectionConfig;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackCompatibility;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.world.flag.FeatureFlagSet;

import net.fabricmc.fabric.impl.resource.pack.FabricPack;

/**
 * The module's host-integration guard, driven from the {@code main} entrypoint declared in this
 * module's {@code fabric.mod.json}.
 *
 * <h2>What it is for</h2>
 *
 * <p>Every rule this module depends on fails SILENTLY on this host if it does not hold. The class
 * still loads, the launch still succeeds, and the wrong answer arrives much later somewhere that
 * names nothing:
 *
 * <ol>
 *   <li><b>A {@code @Unique} instance field initialiser of a mixin is never written into the
 *       target.</b> This is the defect that made this module necessary: {@code Pack.parentsPredicate}
 *       stays {@code null} and the first call to {@code fabric$parentsEnabled} throws
 *       {@code NullPointerException} out of {@code Minecraft.<init>}. A field-initialiser check
 *       cannot see it (the field exists, the member comparison passes) - only calling the method
 *       can. Rule 2 below does exactly that.</li>
 *   <li><b>A {@code transitive-inject-interface} directive that did not take effect</b> leaves a
 *       mod's cast to {@code FabricPack}/{@code FabricResource}/{@code DataResourceStore} throwing
 *       {@code ClassCastException} at some unrelated call site.</li>
 * </ol>
 *
 * <p>A violation throws {@link IllegalStateException} carrying {@link #TOKEN}, out of the module's
 * own entrypoint, which Forbric reports as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
 *
 * <h2>Why every check reads the artefact rather than restating it</h2>
 *
 * <p>The interface-injection pairs are read out of this module's OWN shipped
 * {@code fabric-resource-loader-v1.classtweaker} inside its own jar, and the {@code Pack} behaviour
 * is driven on a real {@link Pack} instance. Neither can drift from what shipped, and neither is a
 * copy of a list written here by hand.
 */
public final class NativeBootstrap implements net.fabricmc.api.ModInitializer {
	/** The name the guard fails by. Named so a log reader can grep for it. */
	public static final String TOKEN = "FORBRIC-RESOURCE-LOADER-BRIDGE-NOT-ARMED";

	private static final String CLASSTWEAKER = "fabric-resource-loader-v1.classtweaker";

	private static boolean installed;

	private NativeBootstrap() {
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Called from the module's {@code main} entrypoint. Idempotent. */
	public static void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println("[Forbric] fabric-resource-loader-v1 native: install");
		verifyBridgesArmed();
		System.out.println("[Forbric] fabric-resource-loader-v1 native: NATIVE-DIVERGENCE-LEDGER (none) "
				+ "- no member of the published surface is refused, and the two design changes are "
				+ "recorded in fabric.mod.json custom.forbric:native.field-initialiser-design");
	}

	/**
	 * Drives every rule this module depends on, on the LOADED classes. Throws by name on the first
	 * violation.
	 */
	public static void verifyBridgesArmed() {
		List<String> failures = new ArrayList<>();

		checkFieldInitialiserDesign(failures);
		checkInterfaceInjections(failures);

		if (!failures.isEmpty()) {
			throw new IllegalStateException(TOKEN + ": " + String.join("; ", failures));
		}
	}

	/**
	 * THE DECISIVE CHECK: build a real {@link Pack} and make the two predicate calls that
	 * {@code ModPackResourcesUtil.refreshAutoEnabledPacks} makes.
	 *
	 * <p>This is silent under every static check. If the field initialiser is dropped the field is
	 * still declared, its type is still right, {@code Pack} still implements {@code FabricPack}, and
	 * the only thing that differs is that the first {@code test} call dereferences {@code null}.
	 */
	private static void checkFieldInitialiserDesign(List<String> failures) {
		PackLocationInfo location = new PackLocationInfo(
				"fabric-resource-loader-v1-guard",
				Component.literal("fabric-resource-loader-v1 guard"),
				PackSource.DEFAULT,
				Optional.empty()
		);
		Pack.ResourcesSupplier supplier = new Pack.ResourcesSupplier() {
			@Override
			public PackResources openPrimary(PackLocationInfo info) {
				throw new UnsupportedOperationException("guard pack is never opened");
			}

			@Override
			public PackResources openFull(PackLocationInfo info, Pack.Metadata metadata) {
				throw new UnsupportedOperationException("guard pack is never opened");
			}
		};
		Pack.Metadata metadata = new Pack.Metadata(
				Component.literal("fabric-resource-loader-v1 guard"),
				PackCompatibility.COMPATIBLE,
				FeatureFlagSet.of(),
				List.of()
		);
		PackSelectionConfig config = new PackSelectionConfig(false, Pack.Position.TOP, false);

		// EVERY constructor of Pack, not just the obvious one. This is the whole point: the measured
		// defect is that the write lands on the FOUR-argument public constructor and is missing from
		// the five-argument one the game actually uses, so a guard that only exercised the public
		// constructor would pass while the game still throws. Both are driven here, and the failure
		// names which one.
		drivePack(failures, "Pack(PackLocationInfo,ResourcesSupplier,Metadata,PackSelectionConfig)",
				() -> new Pack(location, supplier, metadata, config));

		for (java.lang.reflect.Constructor<?> ctor : Pack.class.getDeclaredConstructors()) {
			Class<?>[] params = ctor.getParameterTypes();

			if (params.length != 5) {
				continue;
			}

			String name = "Pack(" + params[0].getSimpleName() + "," + params[1].getSimpleName() + ","
					+ params[2].getSimpleName() + "," + params[3].getSimpleName() + "," + params[4].getSimpleName() + ")";

			try {
				ctor.setAccessible(true);
				drivePack(failures, name, () -> (Pack) ctor.newInstance(location, supplier, metadata, config, List.of()));
			} catch (Throwable t) {
				failures.add("cannot drive " + name + ": " + t);
			}
		}
	}

	/** Builds one Pack and requires the upstream sentinel's answers from it, then requires the setter to take. */
	private static void drivePack(List<String> failures, String via, PackFactory factory) {
		try {
			FabricPack fabricPack = (FabricPack) factory.create();

			// A freshly built Pack must behave exactly as upstream's sentinel made it behave:
			// not hidden, and every parent enabled.
			if (fabricPack.fabric$isHidden()) {
				failures.add("built via " + via + ": a freshly constructed Pack reports "
						+ "fabric$isHidden()=true; upstream's DEFAULT_PARENT_PREDICATE sentinel makes that false");
			}

			if (!fabricPack.fabric$parentsEnabled(Set.of("vanilla"))) {
				failures.add("built via " + via + ": a freshly constructed Pack reports "
						+ "fabric$parentsEnabled(vanilla)=false; upstream's sentinel answers true");
			}

			// And once a caller installs a predicate, that predicate's answers must be the ones returned.
			fabricPack.fabric$setParentsPredicate(enabled -> enabled.contains("enabled"));

			if (!fabricPack.fabric$isHidden()) {
				failures.add("built via " + via + ": after fabric$setParentsPredicate, Pack still reports "
						+ "fabric$isHidden()=false");
			}

			if (!fabricPack.fabric$parentsEnabled(Set.of("enabled"))) {
				failures.add("built via " + via + ": after fabric$setParentsPredicate(s -> s.contains(\"enabled\")), "
						+ "fabric$parentsEnabled([enabled]) returned false");
			}

			if (fabricPack.fabric$parentsEnabled(Set.of("disabled"))) {
				failures.add("built via " + via + ": after fabric$setParentsPredicate(s -> s.contains(\"enabled\")), "
						+ "fabric$parentsEnabled([disabled]) returned true");
			}
		} catch (Throwable t) {
			// An NPE from Pack.fabric$parentsEnabled arrives here, and so does any LinkageError the
			// construction itself hits. Both are failures of the same claim, so both are reported
			// by the same name rather than swallowed.
			failures.add("built via " + via + ": driving a real Pack's parent predicate threw "
					+ t.getClass().getName() + ": " + t.getMessage());
		}
	}

	/** One way of building a {@link Pack}, so both of its constructors can be driven identically. */
	private interface PackFactory {
		Pack create() throws Exception;
	}

	/**
	 * Every {@code transitive-inject-interface} directive in this module's own shipped class
	 * tweaker must have taken effect on the class the JVM will actually use.
	 *
	 * <p>The list is READ FROM THE JAR, not restated here, so a directive added to the tweaker and
	 * not honoured cannot pass unnoticed, and a directive deleted from the tweaker cannot leave a
	 * stale expectation behind. Classes are loaded WITHOUT initialisation
	 * ({@code Class.forName(name, false, loader)}), because the guard runs early and must not run a
	 * Minecraft class's static initialiser.
	 */
	private static void checkInterfaceInjections(List<String> failures) {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		String text = readOwnClassTweaker();

		if (text == null) {
			failures.add("this module's own jar does not contain " + CLASSTWEAKER
					+ ", so the interface-injection directives it depends on cannot be checked");
			return;
		}

		int checked = 0;

		for (String raw : text.split("\n")) {
			String line = raw.trim();

			if (line.isEmpty() || line.startsWith("#") || line.startsWith("classTweaker")) {
				continue;
			}

			String[] parts = line.split("\\s+");

			if (parts.length < 3 || !"transitive-inject-interface".equals(parts[0])) {
				continue;
			}

			checked++;
			Class<?> target;
			Class<?> iface;

			try {
				target = Class.forName(parts[1].replace('/', '.'), false, loader);
				iface = Class.forName(parts[2].replace('/', '.'), false, loader);
			} catch (Throwable t) {
				failures.add("cannot load " + parts[1] + " / " + parts[2] + " to check an "
						+ "interface-injection directive: " + t);
				continue;
			}

			if (!iface.isAssignableFrom(target)) {
				failures.add("transitive-inject-interface did NOT take effect: " + parts[2]
						+ " is not assignable from " + parts[1]
						+ ", so a mod's cast to it throws ClassCastException");
			}
		}

		if (checked == 0) {
			failures.add("this module's own " + CLASSTWEAKER + " declares no "
					+ "transitive-inject-interface directive; the checker found nothing to check, "
					+ "which is not the same as a pass");
		} else {
			System.out.println("[Forbric] fabric-resource-loader-v1 native: guard checked "
					+ checked + " transitive-inject-interface directive(s) against the loaded classes");
		}
	}

	private static String readOwnClassTweaker() {
		try (InputStream in = NativeBootstrap.class.getClassLoader().getResourceAsStream(CLASSTWEAKER)) {
			if (in == null) {
				return null;
			}

			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (Throwable t) {
			return null;
		}
	}
}
