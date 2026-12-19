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

package net.fabricmc.fabric.impl.biome.modification;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import net.minecraft.world.level.biome.Biome;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo.BiomeInfo;

import net.fabricmc.fabric.impl.biome.modification.BiomeWeatherGuard.Refusal;
import net.fabricmc.fabric.impl.biome.modification.BiomeWeatherGuard.RefusalReason;

/**
 * Writes replacement climate settings where the NeoForge host actually reads them.
 *
 * <h2>Why the value has to go here</h2>
 * Measured on 2026-10-23 (see {@code probe/evidence/R7-BIOME-WEATHER-INERT-2026-10-23.md}): upstream's
 * {@code biome.climateSettings = new Biome.ClimateSettings(...)} executes without throwing, on the
 * very same {@code Biome} object the game later reads, and yet both
 * {@code Biome.getBaseTemperature()} and {@code Biome.getModifiedClimateSettings()} still report the
 * old value. The host's {@code field_to_getter} coremod rewrites {@code Biome}'s own reads of
 * {@code climateSettings} into {@code getModifiedClimateSettings()}, which the patched host source
 * implements as:
 *
 * <pre>{@code
 * // probe/analysis/tmp/mc-patched-src/net/minecraft/world/level/biome/Biome.java:453
 * public ClimateSettings getModifiedClimateSettings() {
 *     return this.modifiableBiomeInfo().get().climateSettings();
 * }
 * }</pre>
 *
 * <p>{@code Biome.modifiableBiomeInfo()} is a {@code ModifiableBiomeInfo}; {@code get()} returns the
 * {@code modifiedBiomeInfo} record when one has been built, otherwise the original record captured in
 * the {@code Biome} constructor (patched source line 97). The raw field is copied into that record at
 * construction and the record component is immutable, so replacing the field can never be observed.
 *
 * <h2>Why the record is replaced with a VarHandle instead of a public host call</h2>
 * The host has no public setter for the modified record. Its only public commit point,
 * {@code ModifiableBiomeInfo.applyBiomeModifiers(Holder, List, RegistryAccess)}, is unusable here for
 * two measured reasons:
 *
 * <ul>
 *   <li>it is one-shot: {@code if (this.modifiedBiomeInfo != null) return true;} (NeoForge
 *       {@code ModifiableBiomeInfo.java:79-80}) - by the time Fabric's deferred commit runs, the host
 *       has already called it for every biome, so the call would do nothing;</li>
 *   <li>calling it earlier would itself set {@code modifiedBiomeInfo}, which makes NeoForge's own
 *       {@code runModifiers} call take that early return and silently skip every data-pack biome
 *       modifier.</li>
 * </ul>
 *
 * <p>{@code javap -p} on the deployed NeoForge jar shows exactly one candidate:
 *
 * <pre>{@code
 * private net.neoforged.neoforge.common.world.ModifiableBiomeInfo$BiomeInfo modifiedBiomeInfo;
 * public net.neoforged.neoforge.common.world.ModifiableBiomeInfo$BiomeInfo get();
 * public net.neoforged.neoforge.common.world.ModifiableBiomeInfo$BiomeInfo getModifiedBiomeInfo();
 * }</pre>
 *
 * <p>So this class writes that field - the one {@code get()} reads - with a {@link VarHandle}, and
 * the guard in {@link BiomeWeatherGuard} proves through the host's own consumer getters that the
 * write is observed. If the field ever moves, the guard refuses by name instead of pretending.
 *
 * <h2>Why the record is rebuilt with the other components passed through by reference</h2>
 * {@code BiomeSpecialEffects} is mutated in place by the effects context (that is why water colour
 * already worked before this bridge existed) and the generation/spawn settings objects are mutated in
 * place too. Rebuilding the whole record through {@code BiomeInfo.Builder.copyOf(...)} would run each
 * component through a builder; the record constructor used here keeps the exact same
 * {@code effects}, {@code generationSettings} and {@code mobSpawnSettings} instances, so this weather
 * write cannot invalidate an effects reference that a modifier captured earlier in the same pass.
 */
final class BiomeWeatherBridge {
	private static final Throwable FIELD_LOOKUP_FAILURE;
	private static final VarHandle MODIFIED_BIOME_INFO;

	static {
		Throwable failure = null;
		VarHandle handle = null;

		try {
			// Both classes are on the game class path (unnamed module), so privateLookupIn is allowed.
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(ModifiableBiomeInfo.class, MethodHandles.lookup());
			handle = lookup.findVarHandle(ModifiableBiomeInfo.class, "modifiedBiomeInfo", BiomeInfo.class);
		} catch (ReflectiveOperationException | RuntimeException e) {
			failure = e;
		}

		FIELD_LOOKUP_FAILURE = failure;
		MODIFIED_BIOME_INFO = handle;
	}

	private BiomeWeatherBridge() {
	}

	/**
	 * Replaces the host's modified biome record with one carrying {@code climate}, preserving the
	 * other three components by reference.
	 *
	 * @throws Refusal naming {@link RefusalReason#MODIFIED_INFO_FIELD_UNREACHABLE} if the host field
	 *         could not be reached
	 */
	static void install(ModifiableBiomeInfo info, BiomeInfo current, Biome.ClimateSettings climate) {
		if (MODIFIED_BIOME_INFO == null) {
			throw new Refusal(RefusalReason.MODIFIED_INFO_FIELD_UNREACHABLE,
					"could not obtain a write handle for ModifiableBiomeInfo.modifiedBiomeInfo; the host"
							+ " container cannot be written, so biome weather would be inert",
					FIELD_LOOKUP_FAILURE);
		}

		MODIFIED_BIOME_INFO.set(info,
				new BiomeInfo(climate, current.effects(), current.generationSettings(), current.mobSpawnSettings()));
	}
}
