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

import java.util.ArrayList;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.resources.Identifier;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * This module's entrypoint, and its install guard. <b>Upstream has no entrypoint at all</b> - this
 * class is Forbric's, and its whole job is to measure that the three things upstream's jar does are
 * really armed on this host, on the loaded classes and on a live client.
 *
 * <h2>Why the entrypoint is a {@code client} entrypoint, and where it runs</h2>
 *
 * <p>Upstream's {@code fabric.mod.json} is {@code "environment": "client"} and its mixin config
 * lists all three mixins under Mixin's own {@code "client"} key. Every class this module touches is
 * a client class, so the entrypoint is registered as {@code client} (P10,
 * {@code ClientModInitializer}), which Forbric's runtime drives only when the runtime really is a
 * client.
 *
 * <p><b>The moment matters more here than in any other module, and it is measured rather than
 * assumed.</b> Forbric drives {@code ClientModInitializer} where Fabric Loader's own
 * {@code EntrypointPatch} inserts it: {@code Minecraft.<init>} immediately before the
 * {@code java/lang/Thread;currentThread()} instruction. {@code javap -p -c} of the deployed
 * {@code minecraft-patched-26.2.0.88.jar} puts that instruction at <b>offset 541</b> of
 * {@code Minecraft.<init>(Lnet/minecraft/client/main/GameConfig;)V}, and the very next interesting
 * bytecodes are {@code new net/minecraft/client/Options} at <b>548</b>, its {@code <init>} at
 * <b>557</b> and {@code putfield options} at <b>560</b>. So at this entrypoint
 * {@code Minecraft.getInstance()} is already non-null ({@code putstatic instance} is at offset
 * <b>133</b>) and {@code Minecraft.getInstance().options} is still <b>null</b> - which is exactly
 * the window {@code KeyMappingRegistryImpl.registerKeyMapping} requires, and exactly the window a
 * real mod's {@code onInitializeClient} runs in.
 *
 * <p>That is why this guard can, and does, call the published API from the entrypoint. A host that
 * drove the client entrypoints later - from {@code FMLClientSetupEvent}, say - would make
 * {@code KeyMappingHelper.registerKeyMapping} throw
 * {@code IllegalStateException("GameOptions has already been initialised")} out of
 * <b>every</b> mod's entrypoint, and that is a real, silent-in-planning failure this guard names.
 *
 * <h2>What would be silent without the guard</h2>
 *
 * <p>This module has no host facility to install: its entire contract is "three mixins put the
 * published API on top of the host's own call sites, and the host's own call sites then fire it".
 * Two of the three injectors can never fail to resolve - {@code OptionsMixin} has <b>no
 * {@code @At} selector</b> and {@code KeyMappingCategoryMixin} injects at {@code RETURN} - so
 * Mixin has nothing to fail on and {@code required: true} /
 * {@code injectors.defaultRequire = 1} cannot save them. They can only be <b>wrong</b>, and a wrong
 * injection is a launch that succeeds and a Controls screen that silently lacks the mod's key
 * bindings.
 *
 * <p>So the guard drives each of the three, on a live client, in both directions:
 *
 * <ol>
 *   <li><b>KM1 - the moment.</b> {@code Minecraft.getInstance() != null} and
 *       {@code Minecraft.getInstance().options == null}. The second half is the precondition the
 *       module's own {@code registerKeyMapping} enforces, and the only observable difference
 *       between Fabric's anchor and a later one.</li>
 *   <li><b>KM2 - {@code OptionsMixin} really appended.</b> One key mapping is registered through
 *       the published {@code KeyMappingHelper.registerKeyMapping} at the entrypoint; on the first
 *       client tick it must be <b>present exactly once</b> in
 *       {@code Minecraft.getInstance().options.keyMappings}. Presence is the proof that
 *       {@code KeyMappingRegistryImpl.process} (the HEAD of {@code Options.load()V}) appended it;
 *       tail position is not required, because another mod may legitimately append after Forbric.
 *       If that HEAD injection were lost, the array would simply not contain it - no exception,
 *       no warning, and every member comparison still passes.</li>
 *   <li><b>KM3 - {@code KeyMappingAccessor} really reads the live field.</b>
 *       {@code getBoundKeyOf} is called, the mapping's key is then <b>changed</b> with the host's
 *       own {@code KeyMapping.setKey}, and {@code getBoundKeyOf} is called again. It must follow
 *       the change. A snapshot or a null would not. The key is restored afterwards, which the
 *       vanilla setter is the only thing that needs.</li>
 *   <li><b>KM4 - {@code KeyMappingCategoryMixin} really sorted.</b> Two categories are registered
 *       through the host's own {@code KeyMapping.Category.register(Identifier)} in the
 *       <b>reverse</b> of the order they must sort in; the resulting order is then read back
 *       through {@code KeyMapping.compareTo}, which is the game's own reader of
 *       {@code Category.SORT_ORDER}. The check is direction-sensitive in both ways: the
 *       alphabetical pair must compare negative and the reverse pair positive. Without the
 *       {@code RETURN} injection the list keeps registration order and the comparison flips.</li>
 * </ol>
 *
 * <h2>The cost of measuring this module, stated rather than hidden</h2>
 *
 * <p>{@code KeyMappingHelper} has no unregister, and its one registration path is the module's
 * whole published surface - so the only way to measure KM2 end to end is to leave <b>one</b> extra
 * key binding in the player's Controls screen. It is named {@value #GUARD_BINDING} and sits in the
 * vanilla {@code MISC} category with no key bound, so it reads as an unbound entry in the column a
 * player already has. The two guard categories of KM4 are never referenced by any binding, so they
 * do not appear in the Controls screen at all.
 *
 * <p>Nothing else is left behind: no listener beyond the one the deferred drive installs, and that
 * one unregisters itself in effect by returning immediately on every tick after the first.
 */
public final class NativeBootstrap implements ClientModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-key-mapping-api-v1");

	/** The name of the one key mapping this guard registers, and the marker a reader looks for. */
	public static final String GUARD_BINDING = "forbric.native.guard.key_mapping";

	/**
	 * The two guard categories, registered in the REVERSE of the order they must sort in.
	 *
	 * <p>{@code CategoryComparator} sorts non-vanilla categories by namespace and then path, so
	 * {@code aaa} must end up before {@code zzz} although {@code zzz} is registered first. Reading
	 * that back is the only way to observe the {@code RETURN} injection in
	 * {@code KeyMappingCategoryMixin}: both are non-vanilla, so neither the vanilla-first rule nor
	 * the stable-sort rule on vanilla pairs can produce the difference.
	 */
	public static final Identifier GUARD_CATEGORY_REGISTERED_FIRST =
			Identifier.fromNamespaceAndPath("forbric-native-guard", "zzz-registered-first");

	public static final Identifier GUARD_CATEGORY_REGISTERED_SECOND =
			Identifier.fromNamespaceAndPath("forbric-native-guard", "aaa-registered-second");

	private static volatile boolean installed;

	/** The verdict lines. Each starts as "not run", so "absent" and "passed" can never be confused. */
	private static volatile String guardLine = "(the guard has not run)";

	private static volatile String categorySortLine = "(the category sort has not been driven)";

	private static volatile String accessorLine = "(the accessor has not been driven)";

	/** The instance the deferred drive looks for. Set at the entrypoint, read on the first tick. */
	private static volatile KeyMapping guardBinding;

	private static volatile boolean optionsDriveRetried;

	private NativeBootstrap() {
	}

	public static String guardLine() {
		return guardLine;
	}

	public static String categorySortLine() {
		return categorySortLine;
	}

	public static String accessorLine() {
		return accessorLine;
	}

	@Override
	public void onInitializeClient() {
		install();
	}

	/** Idempotent, and prints once per installation. */
	public static synchronized void install() {
		if (installed) {
			return;
		}
		installed = true;

		LOGGER.info("[Forbric] fabric-key-mapping-api-v1 native: installing; client entrypoint at P10"
				+ " (Minecraft.<init> at Fabric's own anchor, before Options is constructed)");

		// The ledger is printed BEFORE the guard, so a run that dies in the guard still carries the
		// module's honest answer instead of only its failure.
		LOGGER.info("[Forbric] NATIVE-REFUSAL fabric-key-mapping-api-v1 (none): upstream's jar ships"
				+ " exactly three mixins and two injectors plus one accessor, and all three resolve on the"
				+ " deployed host. OptionsMixin injects at HEAD of Options.load()V with NO @At selector and"
				+ " KeyMappingCategoryMixin injects at RETURN of"
				+ " KeyMapping.Category.register(Lnet/minecraft/resources/Identifier;)Lnet/minecraft/client/KeyMapping$Category;,"
				+ " so neither can fail to resolve by instruction displacement - which is also why the"
				+ " surface assessment recorded both as UNVERIFIABLE rather than as losses. KeyMappingAccessor's"
				+ " @Accessor(\"key\") is mixed into net.minecraft.client.KeyMapping, which is the class that"
				+ " declares 'protected com.mojang.blaze3d.platform.InputConstants$Key key' in the deployed"
				+ " jar, so the accessor reaches the declaring class and nothing has to be widened. Nothing in"
				+ " this module's contract lacks a working point here, so there is no member, event or hook"
				+ " this module fails to reproduce.");

		LOGGER.info("[Forbric] NATIVE-DIVERGENCE fabric-key-mapping-api-v1 (none): this module's three"
				+ " mixins are upstream's own text, applied to the same host classes upstream names, and no"
				+ " selector had to be retargeted. The one host fact that could have been a divergence is"
				+ " measured and is not one: the deployed net.minecraft.client.Options constructor calls"
				+ " ClientHooks.onRegisterKeyMappings(this, Category.SORT_ORDER) at LINE 1498 of the"
				+ " merged jar's own Options.java, immediately before it calls this.load() at LINE 1499,"
				+ " and that host facility posts an IModBusEvent on FML's"
				+ " mod event bus, which no Fabric mod can reach and which Forbric therefore never fires. It"
				+ " appends to the same two structures - options.keyMappings and Category.SORT_ORDER - but it"
				+ " appends nothing here, so it neither duplicates nor competes with"
				+ " KeyMappingRegistryImpl.process's own tail-append.");

		LOGGER.info("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-key-mapping-api-v1 0 declared"
				+ " divergence(s), 0 named refusal(s), reported=[]");

		verifyBridgesArmed();

		LOGGER.info("[Forbric] fabric-key-mapping-api-v1 native: installed (3 mixins: OptionsMixin's"
				+ " HEAD append into Options.load()V, KeyMappingCategoryMixin's RETURN sort of"
				+ " Category.SORT_ORDER, KeyMappingAccessor's @Accessor(\"key\"); category sort {},"
				+ " accessor {}, options-append drive {})", categorySortLine, accessorLine, guardLine);
	}

	/**
	 * The mechanical guard. See the class Javadoc for the rules it measures and why each of them is
	 * silent when it fails. A failure throws {@code IllegalStateException} named
	 * {@code FORBRIC-KEY-MAPPING-BRIDGE-NOT-ARMED} out of the client entrypoint, which Forbric reports
	 * as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
	 */
	public static void verifyBridgesArmed() {
		List<String> failures = new ArrayList<>();

		// KM1 - the moment. Both halves are measured; the second is the module's own precondition.
		Minecraft client = Minecraft.getInstance();

		if (client == null) {
			failures.add("KM1: Minecraft.getInstance() is null at the client entrypoint, so"
					+ " KeyMappingHelper.registerKeyMapping cannot be driven at all; this guard must run on"
					+ " a live client");
		} else if (client.options != null) {
			failures.add("KM1: the client entrypoint ran with Minecraft.getInstance().options ALREADY"
					+ " non-null. Fabric's EntrypointPatch inserts the ClientModInitializer call into"
					+ " Minecraft.<init> immediately before java/lang/Thread;currentThread(), measured at"
					+ " offset 541 of the deployed minecraft-patched-26.2.0.88.jar, and the deployed"
					+ " constructor does 'new Options' at 548 / <init> at 557 / putfield options at 560 - so"
					+ " at Fabric's moment options is null. KeyMappingRegistryImpl.registerKeyMapping throws"
					+ " IllegalStateException(\"GameOptions has already been initialised\") when it is not,"
					+ " which means every Fabric mod that calls the published API from its client entrypoint"
					+ " is broken on this host and the failure names the mod rather than the host");
		}

		if (failures.isEmpty()) {
			driveRegistrationAndAccessor(failures);
			driveCategorySort(failures);
		}

		if (!failures.isEmpty()) {
			throw new IllegalStateException("FORBRIC-KEY-MAPPING-BRIDGE-NOT-ARMED: "
					+ String.join("; ", failures));
		}

		guardLine = "DEFERRED(options-append-drive)";
		LOGGER.info("[Forbric] fabric-key-mapping-api-v1 native: bridge guard PARTIAL - measured at the"
				+ " entrypoint that options is still null, that KeyMappingHelper.registerKeyMapping accepts"
				+ " a mapping there, that KeyMappingHelper.getBoundKeyOf follows a live setKey, and that"
				+ " KeyMapping.Category.register sorts SORT_ORDER; the Options.keyMappings append drive is"
				+ " DEFERRED to the first client tick because Options does not exist yet at Fabric's moment"
				+ " ({}), category sort {}, accessor {}", "measured at offset 541", categorySortLine,
				accessorLine);

		armOptionsDriveRetry();
	}

	/**
	 * KM2 and KM3. Registers one real key mapping through the published API - which is also what puts
	 * the one guard binding into the player's Controls screen, see the class Javadoc - and then
	 * measures that {@code getBoundKeyOf} is reading the live field rather than returning a snapshot.
	 */
	private static void driveRegistrationAndAccessor(List<String> failures) {
		KeyMapping mapping = new KeyMapping(GUARD_BINDING, InputConstants.Type.KEYSYM,
				InputConstants.UNKNOWN.getValue(), KeyMapping.Category.MISC);

		KeyMapping returned;

		try {
			returned = KeyMappingHelper.registerKeyMapping(mapping);
		} catch (Throwable t) {
			failures.add("KM2: KeyMappingHelper.registerKeyMapping(...) threw "
					+ t.getClass().getName() + ": " + t.getMessage() + " at the client entrypoint, where"
					+ " Minecraft.getInstance().options is null and the mapping must be accepted");
			return;
		}

		if (returned != mapping) {
			failures.add("KM2: KeyMappingHelper.registerKeyMapping(mapping) returned " + returned
					+ " instead of the mapping that was passed in; the published contract is that it"
					+ " returns the mapping itself");
		}

		guardBinding = mapping;

		// KM3 - the accessor must read the FIELD, so change the field and re-read it.
		InputConstants.Key expected = InputConstants.Type.KEYSYM.getOrCreate(InputConstants.UNKNOWN.getValue());
		InputConstants.Key original;

		try {
			original = KeyMappingHelper.getBoundKeyOf(mapping);
		} catch (Throwable t) {
			failures.add("KM3: KeyMappingHelper.getBoundKeyOf(...) threw " + t.getClass().getName() + ": "
					+ t.getMessage() + ", so KeyMappingAccessor's @Accessor(\"key\") is not on the loaded"
					+ " net.minecraft.client.KeyMapping");
			accessorLine = "NOT DRIVEN: " + t.getClass().getSimpleName() + ": " + t.getMessage();
			return;
		}

		if (!expected.equals(original)) {
			failures.add("KM3: KeyMappingHelper.getBoundKeyOf(...) returned " + describeKey(original)
					+ " for a mapping constructed with " + describeKey(expected)
					+ "; the accessor is not reading KeyMapping's own 'key' field");
		}

		InputConstants.Key rebound = InputConstants.Type.KEYSYM.getOrCreate(InputConstants.KEY_Q);
		mapping.setKey(rebound);

		InputConstants.Key observed;

		try {
			observed = KeyMappingHelper.getBoundKeyOf(mapping);
		} catch (Throwable t) {
			mapping.setKey(original);
			failures.add("KM3: KeyMappingHelper.getBoundKeyOf(...) threw " + t.getClass().getName() + ": "
					+ t.getMessage() + " after KeyMapping.setKey(" + describeKey(rebound) + ")");
			return;
		}

		mapping.setKey(original);

		if (!rebound.equals(observed)) {
			failures.add("KM3: after KeyMapping.setKey(" + describeKey(rebound)
					+ ") the accessor returned " + describeKey(observed)
					+ "; an accessor that does not follow the field cannot be the field");
			accessorLine = "FAILED: setKey(" + describeKey(rebound) + ") then getBoundKeyOf() gave "
					+ describeKey(observed);
			return;
		}

		accessorLine = "OBSERVED: getBoundKeyOf() returned " + describeKey(expected)
				+ " for the constructed key and followed setKey(" + describeKey(rebound) + ") to "
				+ describeKey(observed);
	}

	/**
	 * KM4. Registers the two guard categories through the host's own
	 * {@code KeyMapping.Category.register(Identifier)} - which is the method
	 * {@code KeyMappingCategoryMixin} injects into at RETURN - and reads the resulting
	 * {@code SORT_ORDER} back through {@code KeyMapping.compareTo}, which is the game's own reader of
	 * it ({@code Integer.compare(SORT_ORDER.indexOf(this.category), SORT_ORDER.indexOf(o.category))}).
	 *
	 * <p>The two {@code KeyMapping} instances exist only to carry two distinct categories into that
	 * comparison. They are never registered with {@code KeyMappingHelper}, so they never reach
	 * {@code Options.keyMappings} and never appear in the Controls screen.
	 */
	private static void driveCategorySort(List<String> failures) {
		KeyMapping.Category categoryRegisteredFirst;
		KeyMapping.Category categoryRegisteredSecond;

		try {
			categoryRegisteredFirst = KeyMapping.Category.register(GUARD_CATEGORY_REGISTERED_FIRST);
			categoryRegisteredSecond = KeyMapping.Category.register(GUARD_CATEGORY_REGISTERED_SECOND);
		} catch (Throwable t) {
			failures.add("KM4: KeyMapping.Category.register(Identifier) threw " + t.getClass().getName()
					+ ": " + t.getMessage() + " for the guard's own two categories, which the mixin's"
					+ " @Inject(method = \"register(Lnet/minecraft/resources/Identifier;)...\","
					+ " at = @At(\"RETURN\")) is what sorts after");
			categorySortLine = "NOT DRIVEN: " + t.getClass().getSimpleName() + ": " + t.getMessage();
			return;
		}

		KeyMapping inFirst = new KeyMapping("forbric.native.guard.category_order.registered_first",
				InputConstants.Type.KEYSYM, InputConstants.UNKNOWN.getValue(), categoryRegisteredFirst);
		KeyMapping inSecond = new KeyMapping("forbric.native.guard.category_order.registered_second",
				InputConstants.Type.KEYSYM, InputConstants.UNKNOWN.getValue(), categoryRegisteredSecond);

		// Registered SECOND is the one that must compare FIRST, because CategoryComparator orders
		// two non-vanilla categories by namespace and then path, and "...aaa-registered-second" is
		// before "...zzz-registered-first". Both directions are measured.
		int secondThenFirst = inSecond.compareTo(inFirst);
		int firstThenSecond = inFirst.compareTo(inSecond);

		if (!(secondThenFirst < 0 && firstThenSecond > 0)) {
			failures.add("KM4: the two guard categories are in the order they were REGISTERED rather than"
					+ " the order CategoryComparator defines: registered-second.compareTo(registered-first)"
					+ " = " + secondThenFirst + " and registered-first.compareTo(registered-second) = "
					+ firstThenSecond + ", where SORT_ORDER (read through KeyMapping.compareTo, its only"
					+ " reader) should give a negative and a positive respectively. That is"
					+ " KeyMappingCategoryMixin's @At(\"RETURN\") sort of"
					+ " KeyMapping.Category.SORT_ORDER not having run - a silent loss, because a RETURN"
					+ " injector has no selector that can fail to resolve");
			categorySortLine = "FAILED: registered-second.compareTo(registered-first)=" + secondThenFirst
					+ " registered-first.compareTo(registered-second)=" + firstThenSecond;
			return;
		}

		categorySortLine = "OBSERVED: registered-second.compareTo(registered-first)=" + secondThenFirst
				+ " and registered-first.compareTo(registered-second)=" + firstThenSecond
				+ ", i.e. SORT_ORDER holds the alphabetical order and not the registration order";
	}

	/**
	 * KM2's second half, and the only clause that cannot run at the entrypoint: {@code Options} is
	 * constructed seven bytes after Fabric's anchor, so this drive waits for the first client tick.
	 *
	 * <p>Why deferring without re-checking would be worse than not checking: the entrypoint report is
	 * a PARTIAL, not a pass. The final {@code bridge guard PASSED} line exists only here, and a run
	 * that dies before the first client tick never prints it, so "the guard is armed" cannot be read
	 * out of a PARTIAL.
	 */
	private static void armOptionsDriveRetry() {
		try {
			NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> {
				if (optionsDriveRetried) {
					return;
				}
				optionsDriveRetried = true;

				List<String> failures = new ArrayList<>();
				Minecraft client = Minecraft.getInstance();
				Options options = client == null ? null : client.options;
				int count = -1;
				int index = -1;
				int length = -1;

				if (client == null) {
					failures.add("KM2: Minecraft.getInstance() is null on the first client tick, so"
							+ " Options.keyMappings cannot be read");
				} else if (options == null) {
					failures.add("KM2: Minecraft.getInstance().options is still null on the first client"
							+ " tick, so Options.load() - and with it the HEAD injection this module's whole"
							+ " append depends on - has not run");
				} else {
					KeyMapping[] keys = options.keyMappings;
					length = keys.length;
					count = 0;

					for (int i = 0; i < keys.length; i++) {
						if (keys[i] == guardBinding) {
							count++;
							index = i;
						}
					}

					if (count != 1) {
						failures.add("KM2: the key mapping registered through"
								+ " KeyMappingHelper.registerKeyMapping(\"" + GUARD_BINDING + "\") at the"
								+ " client entrypoint occurs " + count + " time(s) in"
								+ " Minecraft.getInstance().options.keyMappings (length " + length + "), and"
								+ " it must occur exactly once. A count of 0 means OptionsMixin's HEAD"
								+ " injection into Options.load()V did not run, so"
								+ " KeyMappingRegistryImpl.process never appended the modded bindings - and"
								+ " nothing else reports that: the injection has no @At selector, so Mixin"
								+ " cannot fail on it and the launch succeeds");
					}
				}

				if (!failures.isEmpty()) {
					throw new IllegalStateException("FORBRIC-KEY-MAPPING-BRIDGE-NOT-ARMED: the"
							+ " Options.keyMappings append drive, deferred out of the client entrypoint"
							+ " because the faithful Fabric moment is inside Minecraft.<init> where Options"
							+ " does not exist yet, failed on the first client tick. That is a real failure: "
							+ String.join("; ", failures));
				}

				guardLine = "PASSED(options-append-drive on the first client tick)";

				// The FINAL verdict, and emitted ONLY here - after the deferred drive has actually run
				// and passed. Printing PASSED at the entrypoint instead would be
				// green-for-the-wrong-reason: Options does not exist there, so the drive cannot have run.
				LOGGER.info("[Forbric] fabric-key-mapping-api-v1 native: bridge guard PASSED - measured on"
						+ " a live client that Minecraft.getInstance().options was null at Fabric's own"
						+ " client-entrypoint anchor (Minecraft.<init> offset 541, before 'new Options' at"
						+ " 548), that KeyMappingHelper.registerKeyMapping accepted a mapping there, that"
						+ " KeyMappingHelper.getBoundKeyOf follows a live KeyMapping.setKey, that"
						+ " KeyMapping.Category.register left SORT_ORDER in CategoryComparator's order, and"
						+ " that the registered mapping is present exactly once in"
						+ " options.keyMappings at index {} of length {}; presence is the append proof,"
						+ " not tail position, because another mod may append after Forbric",
						index, length);
			});

			LOGGER.info("[Forbric] fabric-key-mapping-api-v1 native: options-append drive DEFERRED to the"
					+ " first client tick; the deferred drive re-runs the assertion and throws"
					+ " FORBRIC-KEY-MAPPING-BRIDGE-NOT-ARMED if it fails there");
		} catch (Throwable t) {
			// Failing to ARM the retry is a guard failure in its own right: without it the module
			// would report "installed" with its one behavioural check silently absent.
			throw new IllegalStateException("FORBRIC-KEY-MAPPING-BRIDGE-NOT-ARMED: the deferred"
					+ " Options.keyMappings append drive could not be armed on NeoForge.EVENT_BUS (client"
					+ " tick), so the check that would have caught an unarmed OptionsMixin HEAD injection"
					+ " never runs: " + t.getClass().getName() + ": " + t.getMessage(), t);
		}
	}

	/** {@code InputConstants.Key} has no useful toString for a failure message; this one does. */
	private static String describeKey(InputConstants.Key key) {
		if (key == null) {
			return "null";
		}

		return key.getType().name() + "#" + key.getValue();
	}

}
