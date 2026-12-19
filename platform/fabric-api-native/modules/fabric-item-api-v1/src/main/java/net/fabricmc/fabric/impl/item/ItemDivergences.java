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

package net.fabricmc.fabric.impl.item;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The named things this module does <b>not</b> reproduce, and the one thing it refuses at the
 * moment it is asked for.
 *
 * <p>Every entry has a name, a reason, and an observable consequence. Nothing here is silent: the
 * declarations are printed at install, the refusals raise by name at the call that triggers them,
 * and the whole ledger is printed again at JVM exit so it appears in every captured run.
 */
public final class ItemDivergences {

	/** What cannot be reproduced at all, with the reason. */
	private static final List<String> NOT_REPRODUCED = List.of(
			"FabricTooltipFlag is NOT interface-injected into net.minecraft.world.item.TooltipFlag, so no host "
					+ "object is an instance of it and a cast to it throws ClassCastException. Two measurements, "
					+ "both taken in the game: (1) the deployed TooltipFlag already extends NeoForge's "
					+ "TooltipFlagExtension, which declares 'default boolean shouldDisplayAllInformation()' with the "
					+ "IDENTICAL erasure and the IDENTICAL default body as FabricTooltipFlag's, so injecting "
					+ "FabricTooltipFlag gives the interface two unrelated maximally-specific defaults for one "
					+ "signature - an IncompatibleClassChangeError on the next invokeinterface, which is what a mod "
					+ "calling flag.shouldDisplayAllInformation() compiles to, and that call WORKS today through "
					+ "TooltipFlagExtension; (2) resolving it the only way an interface can be resolved, by mixing a "
					+ "concrete default into TooltipFlag, was tried and MEASURED to discard the class-tweaker "
					+ "injection entirely: the loaded interface reported interfaces=[TooltipFlagExtension], i.e. the "
					+ "injection reported by the class-tweaker translation was gone by the time the class was "
					+ "defined. What a mod observes: the member itself is still reachable and still answers false by "
					+ "default, through the host's own interface; only 'flag instanceof FabricTooltipFlag' and a cast "
					+ "to it fail, loudly and immediately.");

	/** Divergences that hold from install onwards; printed once and again at exit. */
	private static final List<String> DECLARED = List.of(
			"enchanting-book-allowance: at /enchant and in the enchant_randomly loot function an ENCHANTED_BOOK is "
					+ "accepted for any enchantment, where upstream Fabric's default answer would refuse. Mechanism: "
					+ "NeoForge's patch moved vanilla's \"... || input.is(Items.ENCHANTED_BOOK)\" clause out of the "
					+ "anvil and the book check out of EnchantmentHelper into the host hooks this module bridges "
					+ "(IItemExtension#supportsEnchantment / #isPrimaryItemFor). The clause is restored in the "
					+ "branches where a Fabric hook answers, because dropping it would change the ANVIL away from "
					+ "vanilla; at the two call sites that had no such clause on Fabric it is therefore an addition. "
					+ "Observable consequence, stated exactly: a player holding an enchanted book can /enchant it "
					+ "here, and enchant_randomly can pick an enchantment for a book it would have skipped.",
			"component-map-builder-getOrDefault-inserts: FabricComponentMapBuilder.getOrDefault(type, value) inserts "
					+ "the value into the builder and returns it (upstream's documented contract). NeoForge's "
					+ "DataComponentGetter, which DataComponentMap.Builder already implements, declares a method with "
					+ "the SAME erasure and the SAME return value but no insertion. The JVM permits only one concrete "
					+ "method for that erasure, so one of the two has to be chosen. Fabric's was chosen, because it is "
					+ "the one a Fabric mod reads the documentation of; the return value is identical either way. "
					+ "Observable consequence, stated exactly: after a call, contains(type) is true here and would be "
					+ "false on a host whose default was used, and build() carries the default value explicitly.",
			"enchantment-source-fml-mod-packs: EnchantmentUtil.determineSource is upstream's logic plus one host "
					+ "adaptation. Upstream recognises PackSource.BUILT_IN, ModResourcePackCreator.RESOURCE_PACK_SOURCE "
					+ "and BuiltinModPackSource. On this host a mod's own resources are carried by FML's mod-file pack, "
					+ "whose id is mod/<modid> and whose source is an anonymous PackSource that RLV1's "
					+ "PackSourceTracker does not know; upstream's verbatim check answered DATA_PACK for the test "
					+ "mod's own enchantment. The adaptation classifies resources whose sourcePackId() starts with "
					+ "mod/ as MOD before the upstream PackSource comparisons. It is keyed on the host's pack-id "
					+ "convention, not on a mod id. The server acceptance drive for the two enchantment events asserts "
					+ "the recorded source is MOD and fails by name if that regresses.");

	/** The registry this module writes into at install and reads back from the acceptance mod. */
	private static final Set<String> reported = new LinkedHashSet<>();

	private ItemDivergences() {
	}

	public static List<String> declared() {
		return DECLARED;
	}

	public static List<String> notReproduced() {
		return NOT_REPRODUCED;
	}

	public static List<String> all() {
		List<String> all = new ArrayList<>(NOT_REPRODUCED);
		all.addAll(DECLARED);
		return all;
	}

	public static synchronized void report(String name) {
		reported.add(name);
	}

	public static synchronized List<String> reported() {
		return new ArrayList<>(reported);
	}

	/** Called at install, once per declared divergence, so the log carries the whole ledger. */
	public static void reportDeclared() {
		for (String divergence : DECLARED) {
			report(divergence.substring(0, divergence.indexOf(':')));
			System.out.println("[Forbric] NATIVE-DIVERGENCE fabric-item-api-v1 " + divergence);
		}

		for (String refusal : NOT_REPRODUCED) {
			System.out.println("[Forbric] NATIVE-REFUSAL fabric-item-api-v1 " + refusal);
		}
	}

	/** Printed at JVM exit, so the ledger survives however the process ends. */
	public static void printOnShutdown() {
		System.out.println("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-item-api-v1 "
				+ DECLARED.size() + " declared divergence(s), " + NOT_REPRODUCED.size()
				+ " named refusal(s), reported=" + reported());
	}

	/** A refusal raised at the moment the unanswerable thing is asked for. */
	public static final class Refusal extends IllegalStateException {
		private static final long serialVersionUID = 1L;

		Refusal(String message) {
			super(message);
		}
	}
}
