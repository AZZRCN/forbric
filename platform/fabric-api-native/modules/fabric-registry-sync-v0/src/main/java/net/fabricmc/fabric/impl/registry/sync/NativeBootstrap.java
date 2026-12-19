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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.mojang.serialization.Lifecycle;

import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.registry.FabricRegistry;
import net.fabricmc.fabric.api.event.registry.RegistryEntryAddedCallback;
import net.fabricmc.fabric.api.event.registry.RegistryIdRemapCallback;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents;

/**
 * The module's host-integration guard, driven from the {@code main} entrypoint declared in this
 * module's {@code fabric.mod.json}.
 *
 * <h2>What it is for</h2>
 *
 * <p>Three rules this module depends on fail SILENTLY if they do not hold, and each is checked here by
 * driving the loaded classes rather than by reading a name:
 *
 * <ol>
 *   <li><b>The {@code transitive-inject-interface Registry FabricRegistry} directive really took
 *       effect.</b> Without it {@code Registry} does not carry {@code addAlias}, a mod's cast to
 *       {@code FabricRegistry} throws {@code ClassCastException} somewhere unrelated, and every
 *       member comparison still passes because the class tweaker is not part of the jar's own
 *       signatures.</li>
 *   <li><b>{@code MappedRegistry} really is a {@code ListenableRegistry} and a
 *       {@code RemappableRegistry}.</b> {@link ListenableRegistry#get} throws
 *       {@code IllegalArgumentException("Unsupported registry: ...")} rather than returning
 *       something; the point of checking here is that the throw happens at the module's own
 *       entrypoint instead of inside the first mod that asks for the event.</li>
 *   <li><b>THE DECISIVE ONE: {@code MappedRegistryMixin.aliases} is really initialised.</b> This is
 *       the {@code @Unique} instance field initialiser defect this project has measured: Mixin merges
 *       the field into the target but does not write the initialiser, the field stays
 *       {@code null}, and the injected {@code register} callback then dereferences it on
 *       <b>every registration into every registry</b>. Upstream's source writes
 *       {@code private Map<Identifier, Identifier> aliases = new HashMap<>();}. This module assigns
 *       it in the mixin's own {@code <init>} handler instead
 *       ({@code MappedRegistryMixin.init}), which is the repair this project's default leaves OFF —
 *       so the guard exists to prove the repair is in place, and the first {@code register} call on
 *       a fresh registry would otherwise be a {@code NullPointerException} naming
 *       {@code MappedRegistryMixin} and nothing else.</li>
 * </ol>
 *
 * <p>A violation throws {@link IllegalStateException} carrying {@link #TOKEN} out of the module's
 * entrypoint, which Forbric reports as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
 *
 * <h2>The fourth check is the opposite kind</h2>
 *
 * <p>The module refuses the server-to-client transport (see
 * {@link RegistrySyncDivergences#REFUSALS}). The reason is NOT that
 * {@code ServerConfigurationConnectionEvents.BEFORE_CONFIGURE} refuses registration. Until 2026-10-24 that
 * was true and this check required it, and when fabric-networking-api-v1 wired the configuration events the
 * check failed exactly as it was designed to - which is why it was flipped in the same change. It now
 * requires registration to SUCCEED, and fails if the event ever goes back to refusing.
 *
 * <p>What the transport still lacks is the hook that performs the sync:
 * {@code RegisterConfigurationTasksEvent} is dispatched on FML's mod event bus and this platform has no mod
 * event bus, so nothing is approximated in its place.
 */
public final class NativeBootstrap implements ModInitializer {
	/** The name the guard fails by. Named so a log reader can grep for it. */
	public static final String TOKEN = "FORBRIC-REGISTRY-SYNC-BRIDGE-NOT-ARMED";

	private static final String MODULE = "fabric-registry-sync-v0";
	private static final String CLASSTWEAKER = MODULE + ".classtweaker";

	private static boolean installed;

	public NativeBootstrap() {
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
		System.out.println("[Forbric] " + MODULE + " native: installing; classLoader="
				+ NativeBootstrap.class.getClassLoader().getClass().getSimpleName());

		// Upstream's own entrypoint body, unchanged except where it names a refused event; see
		// FabricRegistryInit for that one edit and why it is an omission rather than a substitute.
		new FabricRegistryInit().onInitialize();

		verifyBridgesArmed();
		announceArmed();

		// Opt-in, off unless -Dforbric.idCensus=<file>: dumps both ends' id tables at their own play
		// join, so a client/server id disagreement can be diffed instead of guessed at (see
		// IdTableCensus).
		IdTableCensus.install();

		for (String name : RegistrySyncDivergences.DIVERGENCES) {
			System.out.println("[Forbric] NATIVE-DIVERGENCE " + MODULE + " " + name + ": "
					+ RegistrySyncDivergences.divergenceReason(name));
		}

		for (String name : RegistrySyncDivergences.REFUSALS) {
			System.out.println("[Forbric] NATIVE-REFUSAL " + MODULE + " " + name + ": "
					+ RegistrySyncDivergences.refusalReason(name));
		}

		System.out.println("[Forbric] NATIVE-DIVERGENCE-LEDGER " + MODULE + " "
				+ RegistrySyncDivergences.DIVERGENCES.size() + " declared divergence(s), "
				+ RegistrySyncDivergences.REFUSALS.size() + " named refusal(s), reported=["
				+ String.join(", ", RegistrySyncDivergences.DIVERGENCES) + "]");

		System.out.println("[Forbric] " + MODULE + " native: installed");
	}

	/**
	 * Drives every rule this module depends on, on the LOADED classes. Throws by name on the first
	 * violation.
	 */
	public static void verifyBridgesArmed() {
		List<String> failures = new ArrayList<>();

		checkInterfaceInjections(failures);
		checkMixinInterfaces(failures);
		checkRegistryBehaves(failures);
		checkBuiltInFreezeIsIdempotent(failures);
		checkTransportRefusalIsStillCorrect(failures);

		if (!failures.isEmpty()) {
			throw new IllegalStateException(TOKEN + ": " + String.join("; ", failures));
		}
	}

	/**
	 * Every {@code transitive-inject-interface} directive in this module's own shipped class tweaker
	 * must have taken effect on the class the JVM will actually use.
	 *
	 * <p>The list is READ FROM THE JAR, not restated here, so a directive added to the tweaker and not
	 * honoured cannot pass unnoticed, and a directive deleted from the tweaker cannot leave a stale
	 * expectation behind. Classes are loaded WITHOUT initialisation
	 * ({@code Class.forName(name, false, loader)}), because the guard runs early and must not run a
	 * Minecraft class's static initialiser.
	 */
	private static void checkInterfaceInjections(List<String> failures) {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		String text = readOwnClassTweaker();

		if (text == null) {
			failures.add("this module's own jar does not contain " + CLASSTWEAKER
					+ ", so the interface-injection directive it depends on cannot be checked");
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

			try {
				Class<?> target = Class.forName(parts[1].replace('/', '.'), false, loader);
				Class<?> iface = Class.forName(parts[2].replace('/', '.'), false, loader);

				if (!iface.isAssignableFrom(target)) {
					failures.add("transitive-inject-interface did NOT take effect: " + parts[2]
							+ " is not assignable from " + parts[1]
							+ ", so Registry.addAlias does not exist and a mod's cast to " + parts[2]
							+ " throws ClassCastException");
				}
			} catch (Throwable t) {
				failures.add("cannot load " + parts[1] + " / " + parts[2] + " to check an "
						+ "interface-injection directive: " + t);
			}
		}

		if (checked == 0) {
			failures.add("this module's own " + CLASSTWEAKER + " declares no "
					+ "transitive-inject-interface directive; the checker found nothing to check, "
					+ "which is not the same as a pass");
		} else {
			System.out.println("[Forbric] " + MODULE + " native: guard checked " + checked
					+ " transitive-inject-interface directive(s) against the loaded classes");
		}
	}

	/**
	 * {@code MappedRegistryMixin} declares {@code implements RemappableRegistry, ListenableRegistry,
	 * FabricRegistry} on {@code MappedRegistry}. A mixin whose only effect is an interface declaration
	 * has NO injector for {@code injectors.defaultRequire} to count, so nothing else in this module's
	 * tooling would notice if it stopped applying.
	 */
	private static void checkMixinInterfaces(List<String> failures) {
		requireAssignable(failures, ListenableRegistry.class, MappedRegistry.class,
				"RegistryEntryAddedCallback.event(registry) and RegistryIdRemapCallback.event(registry)"
						+ " throw IllegalArgumentException(\"Unsupported registry\") for every registry");
		requireAssignable(failures, RemappableRegistry.class, MappedRegistry.class,
				"the whole raw-id remap, and RegistrySyncManager's instanceof test, see nothing");
		requireAssignable(failures, FabricRegistry.class, MappedRegistry.class,
				"addAlias is unreachable on the class every registry actually is");
	}

	private static void requireAssignable(List<String> failures, Class<?> iface, Class<?> target,
			String consequence) {
		if (target == null) {
			failures.add("the target class of an interface-injection check could not be loaded");
			return;
		}

		if (!iface.isAssignableFrom(target)) {
			failures.add(target.getName() + " does not implement " + iface.getName() + ", so " + consequence);
		}
	}

	/**
	 * THE DECISIVE CHECK. A fresh {@link MappedRegistry} is built and driven through the two halves of
	 * this module's contract that a static check cannot see:
	 *
	 * <ol>
	 *   <li>{@code RegistryEntryAddedCallback.event(registry)} returns a real, live {@link Event}, and
	 *       a listener registered on it is invoked with the RAW ID of the entry that was just
	 *       registered. This is the exact member {@code fabric-menu-api-v1} used to borrow, and the
	 *       exact member cyclopscore's menu codec table is populated through.</li>
	 *   <li>{@code FabricRegistry.addAlias(old, new)} makes the alias resolve: {@code containsKey} and
	 *       {@code getValue} must find the aliased entry. This is the half that dereferences
	 *       {@code MappedRegistryMixin.aliases} first, so a dropped {@code @Unique} field initialiser
	 *       fails HERE, on the module's own entrypoint, naming the field's owning mixin.</li>
	 * </ol>
	 *
	 * <p>Nothing here is frozen: a registry is created for the occasion and never put into
	 * {@code BuiltInRegistries.REGISTRY}, so this runs whatever the host's bootstrap order is.
	 */
	private static void checkRegistryBehaves(List<String> failures) {
		MappedRegistry<String> registry;

		try {
			ResourceKey<Registry<String>> registryKey = ResourceKey.createRegistryKey(
					Identifier.fromNamespaceAndPath("forbric", "guard_registry"));
			registry = new MappedRegistry<>(registryKey, Lifecycle.stable(), false);
		} catch (Throwable t) {
			failures.add("cannot construct a MappedRegistry to drive: " + t.getClass().getName() + ": " + t.getMessage());
			return;
		}

		final Identifier entryId = Identifier.fromNamespaceAndPath("forbric", "guard_entry");
		final ResourceKey<String> entryKey = ResourceKey.create(registry.key(), entryId);
		final int[] observedRawId = { Integer.MIN_VALUE };
		final Identifier[] observedId = { null };
		// Counted, not just observed. "Fired" and "fired exactly once" are different claims, and the
		// difference is a real defect this module has already had: upstream's @Inject on the BARE name
		// "register" made Mixin pick one of MappedRegistry's two register overloads, and the first in
		// classfile order is a forwarder into the other - so a selector that matches both would fire the
		// callback twice for one registration. See MappedRegistryMixin.set.
		final int[] fired = { 0 };

		try {
			Event<RegistryEntryAddedCallback<String>> event = RegistryEntryAddedCallback.event(registry);

			if (event == null) {
				failures.add("RegistryEntryAddedCallback.event(registry) returned null; the mixin's"
						+ " fabric_addObjectEvent was never created, so every mod's register() on it"
						+ " throws NullPointerException");
				return;
			}

			event.register((rawId, id, object) -> {
				fired[0]++;
				observedRawId[0] = rawId;
				observedId[0] = id;
			});
		} catch (Throwable t) {
			failures.add("RegistryEntryAddedCallback.event(registry) could not be used: "
					+ t.getClass().getName() + ": " + t.getMessage());
			return;
		}

		try {
			Holder.Reference<String> holder = registry.register(entryKey, "guard-value", RegistrationInfo.BUILT_IN);

			if (holder == null) {
				failures.add("MappedRegistry.register returned null for the guard entry");
			}

			if (observedId[0] == null) {
				failures.add("RegistryEntryAddedCallback did NOT fire for register(ResourceKey, T, RegistrationInfo);"
						+ " MappedRegistryMixin's register injector did not run, and a mod that listens for"
						+ " entries added after it registers is never told");
			} else if (!entryId.equals(observedId[0])) {
				failures.add("RegistryEntryAddedCallback fired with id " + observedId[0] + " instead of " + entryId);
			} else {
				int expected = registry.getId("guard-value");

				if (observedRawId[0] != expected) {
					failures.add("RegistryEntryAddedCallback fired with rawId " + observedRawId[0]
							+ " but the registry assigns " + expected);
				}
			}

			if (fired[0] != 1) {
				failures.add("RegistryEntryAddedCallback fired " + fired[0] + " time(s) for ONE registration. The"
						+ " injector is matching more than one member of MappedRegistry.register, and Mixin's"
						+ " Quantifier.DEFAULT (clampedMax == 1) takes the FIRST in classfile order - which is"
						+ " register(ResourceKey, T, RegistrationInfo), a forwarder that delegates to"
						+ " register(int, ResourceKey, T, RegistrationInfo). Pin the descriptor; see"
						+ " MappedRegistryMixin.set.");
			}
		} catch (Throwable t) {
			failures.add("registering one entry into a fresh MappedRegistry threw "
					+ t.getClass().getName() + ": " + t.getMessage()
					+ " - if this is a NullPointerException the likely cause is MappedRegistryMixin.aliases,"
					+ " whose @Unique instance field initialiser is not written on this host (see"
					+ " MappedRegistryMixin.init)");
			return;
		}

		// The alias half: this is the path that reads the alias map on every lookup.
		final Identifier aliasId = Identifier.fromNamespaceAndPath("forbric", "guard_alias");

		try {
			((FabricRegistry) registry).addAlias(aliasId, entryId);

			if (!registry.containsKey(aliasId)) {
				failures.add("after addAlias(" + aliasId + ", " + entryId + "), containsKey(alias) is false;"
						+ " MappedRegistryMixin's ModifyVariable on the Identifier parameter did not take effect");
			}

			if (!"guard-value".equals(registry.getValue(aliasId))) {
				failures.add("after addAlias(" + aliasId + ", " + entryId + "), getValue(alias) returned "
						+ registry.getValue(aliasId) + " instead of the aliased entry");
			}

			if (RegistryIdRemapCallback.event(registry) == null) {
				failures.add("RegistryIdRemapCallback.event(registry) returned null, so no mod can be told about"
						+ " a remap");
			}
		} catch (Throwable t) {
			failures.add("driving FabricRegistry.addAlias on a fresh MappedRegistry threw "
					+ t.getClass().getName() + ": " + t.getMessage()
					+ " - this is where a dropped @Unique field initialiser (MappedRegistryMixin.aliases)"
					+ " shows up");
		}
	}

	/**
	 * THE CHECK THIS MODULE WAS MISSING, and the one that would have caught the client crash.
	 *
	 * <p>The crash was {@code IllegalStateException: Registry is already frozen} out of
	 * {@code MappedRegistry.validateWrite}, reached from
	 * {@code MinecraftMixin.afterModInit} → {@code BuiltInRegistries.bootStrap()} →
	 * {@code freeze()} → {@code bindBootstrappedTagsToEmpty()} → {@code bindAllTagsToEmpty()}. Every
	 * other check in this class built a <b>fresh</b> {@code MappedRegistry}, and a fresh registry is
	 * never frozen — so no amount of driving a synthetic registry could ever observe the state that
	 * killed the launch. This one drives the HOST's built-in registries instead, through the exact call
	 * the client and server mixins make.
	 *
	 * <p><b>What it can and cannot reach, stated rather than implied.</b> On the dedicated server this
	 * runs and is decisive: NeoForge freezes the built-ins inside {@code ServerModLoader.load} and the
	 * entrypoint is dispatched after it, so a second {@code bootStrap()} used to throw right here. On the
	 * client the crash happens at {@code Minecraft.<init>} offset 541, which is <b>before</b> the
	 * {@code FMLCommonSetupEvent} node the entrypoint is dispatched from — measured: a live client crash
	 * log contains zero {@code native: installing} lines — so no entrypoint guard can be in the room when
	 * it happens. That is why the same invariant is also asserted statically by
	 * {@code ContractCheck}'s RS13–RS15, which run everywhere.
	 */
	private static void checkBuiltInFreezeIsIdempotent(List<String> failures) {
		boolean frozen = BuiltInRegistryFreeze.alreadyFrozen();

		if (!frozen) {
			// Not a failure: on a host that has NOT pre-frozen the built-ins, MinecraftMixin/MainMixin
			// would perform the first freeze themselves - upstream's own behaviour - and driving
			// bootStrap() here would freeze them early for no reason. Say what was measured instead.
			System.out.println("[Forbric] " + MODULE + " native: guard note - the built-in registries are NOT"
					+ " frozen at this entrypoint, so BuiltInRegistries.freeze()'s already-frozen cancellation"
					+ " was not exercised here; MinecraftMixin/MainMixin would then be the first freeze"
					+ " (upstream's behaviour)");
			return;
		}

		try {
			// The exact call both mixins make, onto the exact method the crash came through.
			BuiltInRegistries.bootStrap();
			System.out.println("[Forbric] " + MODULE + " native: guard drove BuiltInRegistries.bootStrap()"
					+ " with every built-in registry already frozen and it returned normally, which is the"
					+ " call that used to abort a client launch with"
					+ " IllegalStateException(Registry is already frozen)");
		} catch (IllegalStateException e) {
			failures.add("BuiltInRegistries.bootStrap() threw IllegalStateException(" + e.getMessage() + ") while"
					+ " every built-in registry was already frozen. That is the client crash exactly:"
					+ " MinecraftMixin.afterModInit (Minecraft.<init> offset 541) and MainMixin.afterModInit"
					+ " (Main.main offset 315) both call it, and BuiltInRegistries.freeze() is not idempotent."
					+ " BuiltInRegistriesMixin.fabric_skipIfAlreadyFrozen must cancel freeze() in this state;"
					+ " BuiltInRegistryFreeze.alreadyFrozen() returned true but the cancellation did not happen.");
		} catch (Throwable t) {
			failures.add("BuiltInRegistries.bootStrap() threw " + t.getClass().getName() + ": " + t.getMessage()
					+ ", which is not the already-frozen failure this guard is about");
		}
	}

	/**
	 * Until 2026-10-24 this guard required {@code BEFORE_CONFIGURE} to REFUSE registration, because that
	 * refusal was the reason this module left its server-to-client transport unarmed. The constant was
	 * then wired (fabric-networking-api-v1's ServerConfigurationConnectionMixin), so the requirement is
	 * inverted: the guard now fails if the constant goes back to refusing, which is what would let this
	 * module's transport note silently start blaming the platform again. The transport stays unarmed as a
	 * SCOPE decision for this round, and the manifest says exactly that.
	 */
	private static void checkTransportRefusalIsStillCorrect(List<String> failures) {
		try {
			ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.register((handler, server) -> { });
		} catch (UnsupportedOperationException refused) {
			failures.add("ServerConfigurationConnectionEvents.BEFORE_CONFIGURE refuses registration ("
					+ refused.getMessage() + "), but fabric-networking-api-v1 wired it on 2026-10-24 from a"
					+ " method hook. A reverted wiring must not pass here: this module's"
					+ " 'registry-sync-server-transport' note would go back to blaming the platform for a"
					+ " limitation that no longer exists.");
		} catch (Throwable t) {
			failures.add("ServerConfigurationConnectionEvents.BEFORE_CONFIGURE threw "
					+ t.getClass().getName() + ": " + t.getMessage()
					+ ", so the wiring this check depends on is not healthy");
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

	/**
	 * Prints the guard's verdict. Kept separate from {@link #verifyBridgesArmed()} so the harness can
	 * require the {@code PASSED} line by name: "the entrypoint did not throw" and "the guard ran" are
	 * different claims.
	 */
	public static void announceArmed() {
		System.out.println("[Forbric] " + MODULE + " native: bridge guard PASSED - measured on the loaded"
				+ " classes before this line was printed: Registry implements FabricRegistry, MappedRegistry"
				+ " implements ListenableRegistry and RemappableRegistry, RegistryEntryAddedCallback fired for a"
				+ " registration into a fresh MappedRegistry with the registry's own raw id, and addAlias made a"
				+ " lookup through the alias resolve to the aliased entry");
	}
}
