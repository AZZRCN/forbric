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

package net.fabricmc.fabric.impl.resource.loader;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;

import net.fabricmc.fabric.api.resource.IdentifiableResourceReloadListener;
import net.fabricmc.fabric.api.resource.ModResourcePack;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.ResourcePackActivationType;
import net.fabricmc.fabric.api.resource.ResourceReloadListenerKeys;
import net.fabricmc.fabric.api.resource.SimpleResourceReloadListener;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.pack.ModPackResources;
import net.fabricmc.fabric.api.resource.v1.pack.PackActivationType;
import net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys;

/**
 * The module's guard, driven from the {@code main} entrypoint declared in this module's
 * {@code fabric.mod.json}.
 *
 * <h2>Why this module needs a guard at all, given that it ships no mixin</h2>
 *
 * <p>{@code fabric-resource-loader-v0} is a deprecated compatibility façade over
 * {@code fabric-resource-loader-v1}, which this project implements natively. Every one of its
 * nine upstream source files is copied verbatim, and every routing point in it is a
 * <b>one-line delegation into v1</b>. That is exactly the shape that fails silently on this host:
 * if a routing line is missing, nothing refuses, no class fails to load, the member comparison
 * still passes, and the only symptom is that a mod's reload listener never runs - a mod's data
 * simply never appears, much later, somewhere that names nothing.
 *
 * <p>So the rule this guard enforces is: <b>every routing point of this façade must be observed
 * to reach v1's implementation, on the loaded classes, before the module claims to be installed.</b>
 *
 * <h2>What it checks, and what it deliberately does NOT do</h2>
 *
 * <ol>
 *   <li><b>Alias identity.</b> Each of the eight {@link ResourceReloadListenerKeys} constants must
 *       be equal to the corresponding {@link ResourceReloaderKeys} constant. A mod that orders a
 *       listener against the deprecated key and a mod that orders against the v1 key must be
 *       talking about the same reloader.</li>
 *   <li><b>Activation mapping.</b> Each {@link ResourcePackActivationType} constant must carry the
 *       matching v1 {@link PackActivationType} in its {@code replacement} field, and
 *       {@link ResourcePackActivationType#isEnabledByDefault()} must answer upstream's table. A
 *       swapped mapping would silently enable a pack the user did not ask for.</li>
 *   <li><b>The decisive one: the registration delegation really reaches v1.</b> A probe listener
 *       whose {@code getFabricId()} returns {@code null} is passed to
 *       {@link ResourceManagerHelper#registerReloadListener(IdentifiableResourceReloadListener)}.
 *       If the delegation is present, the call arrives inside
 *       {@code ResourceLoaderImpl.registerReloadListener}, whose first statement is v1's own
 *       {@code Objects.requireNonNull(id, "The listener identifier should not be null.")} - so the
 *       guard requires <b>that exact exception with that exact message</b>. A missing delegation
 *       produces no exception at all; a re-implemented one produces a different message. The probe
 *       registers nothing, because v1 rejects it before its map is touched.</li>
 *   <li><b>The façade is wired to v1 and is stable per pack type.</b>
 *       {@code ResourceManagerHelper.get(type)} must answer the same instance every time, and that
 *       instance's {@code resourceLoader} field must be the very object {@code ResourceLoader.get}
 *       answers for the same type - not a stale or independent copy.</li>
 *   <li><b>The {@link SimpleResourceReloadListener} bridge.</b> Its default
 *       {@code reload(...)} must run {@code load} and then {@code apply}, and must carry the loaded
 *       object across the preparation barrier. This is the only behaviour in the module that is not
 *       a one-line delegation, and a broken bridge means a mod's listener never loads its data.</li>
 *   <li><b>Type shape.</b> {@code ModResourcePack} must still be a {@link ModPackResources}, and
 *       {@code SimpleSynchronousResourceReloadListener} must still be both an
 *       {@link IdentifiableResourceReloadListener} and a {@link ResourceManagerReloadListener} -
 *       a mod writes {@code implements SimpleSynchronousResourceReloadListener} and the compiler
 *       depends on both halves.</li>
 * </ol>
 *
 * <p><b>What it does NOT check, said plainly.</b> The ordering delegation
 * ({@code ResourceManagerHelperImpl.registerReloadListener} also calls
 * {@code addListenerOrdering(dependency, id)}) is <b>not</b> verified here. v1 only reaches that
 * line after a successful registration, so observing it at runtime would require leaving a
 * permanent no-op listener in a real pack-type registry, and this guard deliberately mutates
 * nothing. That route is verified instead by {@code tools/ContractCheck.java}'s
 * {@code -- behaviour: fabric-resource-loader-v0 --} section, which drives it in a throwaway class
 * loader over the module jars (no game, no shared registry) and, independently, requires the
 * {@code addListenerOrdering} call site to be present in the shipped class file.
 *
 * <p>A violation throws {@link IllegalStateException} carrying {@link #TOKEN}, out of the module's
 * own entrypoint, which Forbric reports as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
 */
@SuppressWarnings("deprecation") // This guard exists to exercise the deprecated surface; that is the point.
public final class NativeBootstrap implements net.fabricmc.api.ModInitializer {
	/** The name the guard fails by. Named so a log reader can grep for it. */
	public static final String TOKEN = "FORBRIC-RESOURCE-LOADER-V0-BRIDGE-NOT-ARMED";

	/**
	 * v1's own text. The guard requires this exact message, because it is what proves the call
	 * arrived inside {@code ResourceLoaderImpl.registerReloadListener} rather than stopping at a
	 * local null check.
	 */
	private static final String V1_NULL_ID_MESSAGE = "The listener identifier should not be null.";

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
		System.out.println("[Forbric] fabric-resource-loader-v0 native: install");
		verifyBridgesArmed();
		System.out.println("[Forbric] fabric-resource-loader-v0 native: NATIVE-DIVERGENCE-LEDGER (none) "
				+ "- this module ships no mixin, no class tweaker and no refused member; its whole "
				+ "contract is a delegation into fabric-resource-loader-v1, and every routing point "
				+ "that can be observed without mutating a live registry has been observed.");
	}

	/** Drives every rule this module depends on, on the LOADED classes. Throws by name on the first violation. */
	public static void verifyBridgesArmed() {
		List<String> failures = new ArrayList<>();

		checkTypeShape(failures);
		checkAliasKeys(failures);
		checkActivationTypes(failures);
		checkRegistrationReachesV1(failures);
		checkFacadeWiring(failures);
		checkSimpleListenerBridge(failures);

		if (!failures.isEmpty()) {
			throw new IllegalStateException(TOKEN + ": " + String.join("; ", failures));
		}
	}

	/** A mod writes these interfaces in its own {@code implements} clause; both halves must survive. */
	private static void checkTypeShape(List<String> failures) {
		if (!ModPackResources.class.isAssignableFrom(ModResourcePack.class)) {
			failures.add("ModResourcePack is no longer a " + ModPackResources.class.getName()
					+ ", so a mod that implements it stops being a mod pack as far as v1 is concerned");
		}

		if (!IdentifiableResourceReloadListener.class.isAssignableFrom(SimpleSynchronousResourceReloadListener.class)
				|| !ResourceManagerReloadListener.class.isAssignableFrom(SimpleSynchronousResourceReloadListener.class)) {
			failures.add("SimpleSynchronousResourceReloadListener no longer extends both"
					+ " IdentifiableResourceReloadListener and ResourceManagerReloadListener, so upstream's"
					+ " promise to a mod that writes 'implements SimpleSynchronousResourceReloadListener' is broken");
		}
	}

	/**
	 * The eight deprecated keys must be the same reloader identities v1's own keys name. Compared by
	 * equality rather than by reference: the claim that matters to a mod is that ordering against
	 * either key reaches the same reloader, and a null (a deleted initialiser) fails this.
	 */
	private static void checkAliasKeys(List<String> failures) {
		requireSame(failures, "ResourceReloadListenerKeys.SOUNDS", ResourceReloadListenerKeys.SOUNDS,
				ResourceReloaderKeys.Client.SOUNDS);
		requireSame(failures, "ResourceReloadListenerKeys.FONTS", ResourceReloadListenerKeys.FONTS,
				ResourceReloaderKeys.Client.FONTS);
		requireSame(failures, "ResourceReloadListenerKeys.MODELS", ResourceReloadListenerKeys.MODELS,
				ResourceReloaderKeys.Client.MODELS);
		requireSame(failures, "ResourceReloadListenerKeys.LANGUAGES", ResourceReloadListenerKeys.LANGUAGES,
				ResourceReloaderKeys.Client.LANGUAGES);
		requireSame(failures, "ResourceReloadListenerKeys.TEXTURES", ResourceReloadListenerKeys.TEXTURES,
				ResourceReloaderKeys.Client.TEXTURES);
		requireSame(failures, "ResourceReloadListenerKeys.RECIPES", ResourceReloadListenerKeys.RECIPES,
				ResourceReloaderKeys.Server.RECIPES);
		requireSame(failures, "ResourceReloadListenerKeys.ADVANCEMENTS", ResourceReloadListenerKeys.ADVANCEMENTS,
				ResourceReloaderKeys.Server.ADVANCEMENTS);
		requireSame(failures, "ResourceReloadListenerKeys.FUNCTIONS", ResourceReloadListenerKeys.FUNCTIONS,
				ResourceReloaderKeys.Server.FUNCTIONS);
	}

	private static void requireSame(List<String> failures, String name, Object ours, Object v1) {
		if (ours == null || !ours.equals(v1)) {
			failures.add(name + " is " + ours + " and the v1 key it must alias is " + v1
					+ ", so a mod ordering against the deprecated key orders against a different reloader");
		}
	}

	/**
	 * The three activation types and the v1 constant each one stands for.
	 *
	 * <p>{@code replacement} is package-private in upstream's own source, which is why it is read
	 * reflectively here. The field is in THIS module and so is the reading class, so this is not a
	 * cross-module access and does not depend on the host opening a package.
	 */
	private static void checkActivationTypes(List<String> failures) {
		ResourcePackActivationType[] values = ResourcePackActivationType.values();
		String[] names = { "NORMAL", "DEFAULT_ENABLED", "ALWAYS_ENABLED" };
		PackActivationType[] expected = { PackActivationType.NORMAL, PackActivationType.DEFAULT_ENABLED,
				PackActivationType.ALWAYS_ENABLED };
		boolean[] enabledByDefault = { false, true, true };

		if (values.length != names.length) {
			failures.add("ResourcePackActivationType has " + values.length + " constant(s) and upstream has "
					+ names.length + ": " + java.util.Arrays.toString(values));
			return;
		}

		Field replacement;

		try {
			replacement = ResourcePackActivationType.class.getDeclaredField("replacement");
			replacement.setAccessible(true);
		} catch (Throwable t) {
			failures.add("cannot read ResourcePackActivationType.replacement to check the v1 mapping: " + t);
			return;
		}

		for (int i = 0; i < values.length; i++) {
			if (!names[i].equals(values[i].name())) {
				failures.add("ResourcePackActivationType constant " + i + " is " + values[i].name()
						+ " and upstream's is " + names[i] + "; the ordinal is part of how it is stored");
				continue;
			}

			if (values[i].isEnabledByDefault() != enabledByDefault[i]) {
				failures.add("ResourcePackActivationType." + names[i] + ".isEnabledByDefault() is "
						+ values[i].isEnabledByDefault() + " and upstream answers " + enabledByDefault[i]
						+ ", so a built-in pack would be enabled or disabled against the user's wish");
			}

			try {
				Object actual = replacement.get(values[i]);

				if (actual != expected[i]) {
					failures.add("ResourcePackActivationType." + names[i] + " maps to " + actual
							+ " and it must map to the v1 constant PackActivationType." + names[i]);
				}
			} catch (Throwable t) {
				failures.add("cannot read ResourcePackActivationType." + names[i] + ".replacement: " + t);
			}
		}
	}

	/**
	 * THE DECISIVE CHECK. A probe whose id is {@code null} must be rejected by v1's own
	 * {@code Objects.requireNonNull} with v1's own message - which can only happen if the call
	 * actually left this module. Nothing is registered: v1 refuses before storing anything.
	 */
	private static void checkRegistrationReachesV1(List<String> failures) {
		IdentifiableResourceReloadListener probe = new IdentifiableResourceReloadListener() {
			@Override
			public Identifier getFabricId() {
				return null;
			}

			@Override
			public java.util.Collection<Identifier> getFabricDependencies() {
				// Empty on purpose: with the delegation missing, this makes the call a clean no-op
				// rather than a different exception from the ordering line, so the two are told apart.
				return java.util.List.of();
			}

			@Override
			public CompletableFuture<Void> reload(PreparableReloadListener.SharedState store, Executor prepareExecutor,
					PreparableReloadListener.PreparationBarrier barrier, Executor applyExecutor) {
				return CompletableFuture.completedFuture(null);
			}
		};

		try {
			ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(probe);
			failures.add("registerReloadListener with a null listener id completed without an exception: the"
					+ " delegation into fabric-resource-loader-v1's ResourceLoader.registerReloadListener is"
					+ " gone, so every mod reload listener registered through the deprecated helper is"
					+ " silently never registered at all");
		} catch (NullPointerException e) {
			if (!V1_NULL_ID_MESSAGE.equals(e.getMessage())) {
				failures.add("registerReloadListener with a null listener id threw NullPointerException with"
						+ " message '" + e.getMessage() + "' and v1's own ResourceLoaderImpl throws '"
						+ V1_NULL_ID_MESSAGE + "'; the call did not reach v1's implementation");
			}
		} catch (Throwable t) {
			failures.add("registerReloadListener with a null listener id threw " + t.getClass().getName()
					+ ": " + t.getMessage() + " instead of v1's own NullPointerException");
		}
	}

	/** The helper is a per-pack-type singleton and its {@code resourceLoader} field is v1's own instance. */
	private static void checkFacadeWiring(List<String> failures) {
		for (PackType type : PackType.values()) {
			ResourceManagerHelper first = ResourceManagerHelper.get(type);
			ResourceManagerHelper again = ResourceManagerHelper.get(type);

			if (first == null) {
				failures.add("ResourceManagerHelper.get(" + type + ") answered null");
				continue;
			}

			if (first != again) {
				failures.add("ResourceManagerHelper.get(" + type + ") answered two different instances;"
						+ " upstream memoises one per pack type and a mod may compare them");
			}

			ResourceLoader v1 = ResourceLoader.get(type);

			try {
				Field field = first.getClass().getDeclaredField("resourceLoader");
				field.setAccessible(true);
				Object wired = field.get(first);

				if (wired != v1) {
					failures.add("ResourceManagerHelper for " + type + " is wired to " + wired
							+ " and ResourceLoader.get(" + type + ") answers " + v1
							+ "; registrations made through the deprecated helper would not reach the"
							+ " same v1 registry a v1 mod registers into");
				}
			} catch (Throwable t) {
				failures.add("cannot read the resourceLoader field of " + first.getClass().getName()
						+ " to check the façade wiring: " + t);
			}
		}
	}

	/**
	 * The one behaviour in this module that is not a delegation: v1's {@code SimpleReloadListener}
	 * turned into the deprecated {@code SimpleResourceReloadListener}'s load/apply pair.
	 */
	private static void checkSimpleListenerBridge(List<String> failures) {
		List<String> seen = new ArrayList<>();

		SimpleResourceReloadListener<String> listener = new SimpleResourceReloadListener<>() {
			@Override
			public Identifier getFabricId() {
				return Identifier.fromNamespaceAndPath("forbric", "resource_loader_v0_guard");
			}

			@Override
			public CompletableFuture<String> load(ResourceManager manager, Executor executor) {
				seen.add("load");
				return CompletableFuture.completedFuture("payload");
			}

			@Override
			public CompletableFuture<Void> apply(String data, ResourceManager manager, Executor executor) {
				seen.add("apply:" + data);
				return CompletableFuture.completedFuture(null);
			}
		};

		Executor direct = Runnable::run;
		// An anonymous class rather than a lambda: PreparationBarrier.wait is a GENERIC method, and a
		// lambda cannot implement a generic functional descriptor.
		PreparableReloadListener.PreparationBarrier barrier = new PreparableReloadListener.PreparationBarrier() {
			@Override
			public <T> CompletableFuture<T> wait(T value) {
				return CompletableFuture.completedFuture(value);
			}
		};

		try {
			PreparableReloadListener.SharedState state =
					new PreparableReloadListener.SharedState(null);
			listener.reload(state, direct, barrier, direct).join();
		} catch (Throwable t) {
			failures.add("driving SimpleResourceReloadListener.reload threw " + t.getClass().getName()
					+ ": " + t.getMessage() + "; a mod's listener would never load its data");
			return;
		}

		List<String> expected = List.of("load", "apply:payload");

		if (!expected.equals(seen)) {
			failures.add("SimpleResourceReloadListener.reload ran " + seen + " and upstream's bridge runs "
					+ expected + " (load, then the barrier, then apply with the loaded object)");
		}
	}
}
