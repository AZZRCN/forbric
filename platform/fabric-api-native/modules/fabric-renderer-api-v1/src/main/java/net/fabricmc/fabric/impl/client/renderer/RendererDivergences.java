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

package net.fabricmc.fabric.impl.client.renderer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * This module's reported divergences and its one named refusal.
 *
 * <p>The two lists are printed at install and again in a {@code NATIVE-DIVERGENCE-LEDGER} line at JVM
 * exit, so a captured run carries the whole honest surface. {@code ContractCheck} asserts the lists
 * are exactly what {@code fabric.mod.json} says, and
 * {@code probe/run-native-fabric-e2e.ps1} collects the {@code NATIVE-DIVERGENCE} lines - so an
 * invented entry fails the build and an omitted one fails the run.
 *
 * <h2>Why the divergence list is empty, and why that is a result rather than a hole</h2>
 *
 * <p>Nothing this module wires fires at a different moment or with different arguments than
 * upstream. The places where the host forced a decision are resolutions or a host-seam
 * adaptation rather than divergences:
 *
 * <ul>
 *   <li>the two conflicting default methods on {@code BlockStateModel}
 *       ({@code createGeometryKey}, {@code particleMaterial(level,pos,state)}) are resolved by a
 *       concrete declaration in {@code BlockStateModelMixin}, and both NeoForge's and Fabric's
 *       defaults have the same body - {@code javap -p -c} shows NeoForge's
 *       {@code createGeometryKey} returning {@code null} and its {@code particleMaterial}
 *       delegating to the no-argument method, which is what Fabric's do. The resolution changes no
 *       answer, so there is nothing to label.</li>
 *   <li>the one place the host really did replace a mechanism - upstream's F3 debug-entry
 *       registration - is REFUSED rather than mapped, and it is in the refusal list below.</li>
 * </ul>
 */
public final class RendererDivergences {
	/**
	 * Runtime divergences: things that ARE wired but fire at a different moment or with different
	 * arguments than upstream.
	 *
	 * <p>One entry. It is the only place in this module where the host asks the same question at the
	 * same call site with a DIFFERENT argument set, and it is declared rather than papered over.
	 */
	private static final List<String> DECLARED = List.of(
			"material-flags-random-source-dropped: upstream redirects three vanilla call sites from"
			+ " BlockStateModel.hasMaterialFlag(int) / collectParts(RandomSource, List) to Fabric's"
			+ " CONTEXT-AWARE overloads, synthesising the level, position, state and a RandomSource"
			+ " itself. The deployed host has already widened two of those call sites -"
			+ " LevelExtractor.extractBlockOutline and SubmitNodeCollection.submitMovingBlock now call"
			+ " BlockStateModel.hasMaterialFlag(BlockAndTintGetter, BlockPos, BlockState, int), which"
			+ " BlockStateModelExtension declares - so those two redirects are OBSOLETED rather than"
			+ " retargeted, and this is the clause that is NOT delivered: NeoForge's overload has NO"
			+ " RandomSource parameter, while Fabric's has one. A model that overrides Fabric's"
			+ " materialFlags(BlockAndTintGetter, BlockPos, BlockState, RandomSource) will therefore NOT be"
			+ " consulted through this host's material-flag path - it falls back to"
			+ " materialFlags(). Bridging it was rejected because upstream SYNTHESISES that random"
			+ " (blockState.getSeed(randomSeedPos)), so a bridge would have to declare"
			+ " hasMaterialFlag(level,pos,state,flag) concretely and take the call site over from"
			+ " NeoForge's own 3-ary materialFlags(level,pos,state) - replacing the answer of every"
			+ " NeoForge-style model that overrides it. Trading one silent substitution for another is not"
			+ " a port. MEASURED, and it is why this costs the headline goal nothing: no class in the"
			+ " deployed Sodium jar (sodium-fabric-0.9.2+mc26.2.jar) implements FabricBlockStateModel or"
			+ " overrides materialFlags/hasMaterialFlag at all - the only three Sodium classes that name"
			+ " those symbols are FRAPIEmitter, NonTerrainBlockRenderContext and EntityRenderer, and the"
			+ " second of those implements AltModelBlockRenderer and QuadTransform, i.e. it CONSUMES"
			+ " FRAPI rather than providing a model."
			+ " The third call site, LevelRenderer.submitBlockDestroyAnimation's collectParts, IS"
			+ " reproduced - its widened form carries the RandomSource, so the same arguments are available"
			+ " and only the selector moved.");

	/**
	 * The one thing this module does not reproduce.
	 *
	 * <p>Each entry names the thing and then the measurement that makes it a refusal. These are NOT
	 * event constants - this module publishes no event - so they are listed here rather than in
	 * {@code divergences-reported-at-runtime}, which ContractCheck requires to name a real public
	 * field of a class in this module's packages.
	 */
	private static final List<String> REFUSED = List.of(
			"debug-entry-registration: upstream's net.fabricmc.fabric.impl.client.renderer.DebugOverlayClient"
			+ " registers an F3 debug entry in a static initialiser by calling"
			+ " net.minecraft.client.gui.components.debug.DebugScreenEntries.register(Identifier,"
			+ " DebugScreenEntry). The deployed DebugScreenEntries has NO public register at all - javap"
			+ " shows only allEntries(), getEntry(Identifier), the PROFILES field and a package-private"
			+ " registerModdedDebugEntries() - and NeoForge replaced the call with"
			+ " net.neoforged.neoforge.client.event.RegisterDebugEntriesEvent, which"
			+ " registerModdedDebugEntries() constructs and posts with"
			+ " net.neoforged.fml.ModLoader.postEvent (javap -p -c). That event implements"
			+ " net.neoforged.fml.event.IModBusEvent, i.e. it lives on FML's MOD event bus, and Forbric has"
			+ " no mod-event-bus facility: measured, getModEventBus, IModBusEvent and ModLoader. occur ZERO"
			+ " times under platform/neoforge/src, and every native module binds on NeoForge.EVENT_BUS, which"
			+ " is the game bus. Reaching it would mean a module linking FML's mod-bus API, which is host"
			+ " territory the module contract keeps out. What is refused is ONE F3 DIAGNOSTIC LINE: it"
			+ " touches no member of net.fabricmc.fabric.api.client.renderer.v1.*, and nothing Sodium uses."
			+ " Writing into DebugScreenEntries.allEntries() - a public map - was rejected as the"
			+ " approximation it is: it would skip the profile bookkeeping register() performs."
			+ " ContractCheck re-measures all three facts, so if a future host restores a public register the"
			+ " build fails and says this refusal is obsolete.");

	private static final Set<String> REPORTED = Collections.synchronizedSet(new LinkedHashSet<>());

	private RendererDivergences() {
	}

	public static List<String> declared() {
		return new ArrayList<>(DECLARED);
	}

	public static List<String> refused() {
		return new ArrayList<>(REFUSED);
	}

	public static synchronized void report(String name) {
		REPORTED.add(name);
	}

	public static synchronized List<String> reported() {
		return new ArrayList<>(REPORTED);
	}

	/** Called at install, once per entry, so the log carries the whole honest surface. */
	public static void reportDeclared() {
		for (String divergence : DECLARED) {
			report(divergence.substring(0, divergence.indexOf(':')));
			System.out.println("[Forbric] NATIVE-DIVERGENCE fabric-renderer-api-v1 " + divergence);
		}

		for (String refusal : REFUSED) {
			report(refusal.substring(0, refusal.indexOf(':')));
			System.out.println("[Forbric] NATIVE-REFUSAL fabric-renderer-api-v1 " + refusal);
		}

		if (DECLARED.isEmpty()) {
			// Saying so in the log is the point: a reader must be able to tell "this module has no
			// runtime divergence" from "this module forgot to print them".
			System.out.println("[Forbric] NATIVE-DIVERGENCE fabric-renderer-api-v1 (none)");
		}
	}

	/** Printed at JVM exit, so the ledger survives however the process ends. */
	public static void printOnShutdown() {
		System.out.println("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-renderer-api-v1 "
				+ DECLARED.size() + " declared divergence(s), " + REFUSED.size()
				+ " named refusal(s), reported=" + reported());
	}
}
