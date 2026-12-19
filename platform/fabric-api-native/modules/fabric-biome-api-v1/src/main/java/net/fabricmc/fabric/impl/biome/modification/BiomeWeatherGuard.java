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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.world.level.biome.Biome;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo.BiomeInfo;

/**
 * Proves, once, that the host's own view of a biome answers with a value installed through
 * {@link BiomeWeatherBridge} - or refuses by name.
 *
 * <h2>What makes this guard able to fail</h2>
 * It does not read the value back through the write path. It installs a distinctive four-component
 * probe and then reads it through three different host readers:
 *
 * <ol>
 *   <li>{@code Biome.getBaseTemperature()} - the reader the game uses; on this host it is a
 *       {@code GETFIELD climateSettings} that NeoForge's {@code field_to_getter} coremod rewrites to
 *       {@code getModifiedClimateSettings()} (patched source line 242-244, field javadoc line 68);</li>
 *   <li>{@code Biome.hasPrecipitation()} - a second, independent rewritten reader (line 104-106);</li>
 *   <li>{@code Biome.getModifiedClimateSettings()} - NeoForge's public accessor for the record itself
 *       (line 453-455).</li>
 * </ol>
 *
 * <p>If any of the three disagrees with the probe, the bridge is writing somewhere the host does not
 * read and the guard throws a {@link Refusal} with a named reason. Concretely, the pre-fix code -
 * writing only {@code Biome.climateSettings} - fails check 1 because the field the game reads was
 * never the one written; a host that stopped redirecting the field read fails checks 1 and 2; a host
 * that moved the container field fails with {@code MODIFIED_INFO_FIELD_UNREACHABLE}; a host that has
 * not built its modified record yet fails with {@code NEOFORGE_MODIFIER_PASS_NOT_RUN}.
 *
 * <p>The failure is a startup abort, not a log line: the server thread's uncaught-exception handler
 * reports it and the harness cannot pass. A guard that only logged would be the kind of check this
 * project forbids.
 */
final class BiomeWeatherGuard {
	private static final Logger LOGGER = LoggerFactory.getLogger(BiomeWeatherGuard.class);

	/** Implausible values, chosen so a probe read cannot be confused with a vanilla number. */
	private static final float PROBE_TEMPERATURE = 0.1234567F;
	private static final float PROBE_DOWNFALL = 0.7654321F;

	private static boolean verified;

	private BiomeWeatherGuard() {
	}

	enum RefusalReason {
		/** NeoForge's biome-modifier pass has not built the modified record; writing one now would hide it. */
		NEOFORGE_MODIFIER_PASS_NOT_RUN,
		/** The host's {@code modifiedBiomeInfo} field could not be reached, so nothing can be installed. */
		MODIFIED_INFO_FIELD_UNREACHABLE,
		/** {@code Biome.getBaseTemperature()} - the game's own reader - did not see the probe. */
		BASE_TEMPERATURE_NOT_BRIDGED,
		/** {@code Biome.hasPrecipitation()} did not see the probe. */
		PRECIPITATION_NOT_BRIDGED,
		/** {@code Biome.getModifiedClimateSettings()} did not return the installed record. */
		MODIFIED_CLIMATE_SETTINGS_NOT_BRIDGED,
		/** Restoring the pre-probe record did not read back, so the probe would leak into the world. */
		RESTORE_FAILED
	}

	static final class Refusal extends IllegalStateException {
		private final RefusalReason reason;

		Refusal(RefusalReason reason, String detail) {
			this(reason, detail, null);
		}

		Refusal(RefusalReason reason, String detail, Throwable cause) {
			super("FORBRIC-BIOME-WEATHER-GUARD " + reason.name() + ": " + detail, cause);
			this.reason = reason;
		}

		RefusalReason reason() {
			return reason;
		}
	}

	/**
	 * Fails by name if the host has not built a modified record for this biome. Installing one before
	 * that pass would make {@code ModifiableBiomeInfo.applyBiomeModifiers} return early and silently
	 * skip every NeoForge data-pack biome modifier.
	 */
	static void requireModifierPassApplied(Biome biome) {
		if (biome.modifiableBiomeInfo().getModifiedBiomeInfo() == null) {
			throw new Refusal(RefusalReason.NEOFORGE_MODIFIER_PASS_NOT_RUN,
					"no modified biome record exists, so the host's biome-modifier pass has not run;"
							+ " committing Fabric's weather now would suppress it");
		}
	}

	/**
	 * Runs the probe once per JVM, on the first biome about to be committed, and restores that biome
	 * before returning.
	 */
	static synchronized void verifyHostOnFirstUse(Biome biome) {
		if (verified) {
			return;
		}

		ModifiableBiomeInfo info = biome.modifiableBiomeInfo();
		BiomeInfo current = info.get();
		Biome.ClimateSettings before = current.climateSettings();

		boolean probePrecipitation = !before.hasPrecipitation();
		float probeTemperature = before.temperature() == PROBE_TEMPERATURE ? PROBE_TEMPERATURE + 1.0F : PROBE_TEMPERATURE;
		Biome.TemperatureModifier probeModifier = before.temperatureModifier() == Biome.TemperatureModifier.NONE
				? Biome.TemperatureModifier.FROZEN
				: Biome.TemperatureModifier.NONE;
		float probeDownfall = before.downfall() == PROBE_DOWNFALL ? PROBE_DOWNFALL + 1.0F : PROBE_DOWNFALL;
		Biome.ClimateSettings probe = new Biome.ClimateSettings(probePrecipitation, probeTemperature, probeModifier, probeDownfall);

		BiomeWeatherBridge.install(info, current, probe);

		try {
			float seenTemperature = biome.getBaseTemperature();

			if (Float.compare(seenTemperature, probeTemperature) != 0) {
				throw new Refusal(RefusalReason.BASE_TEMPERATURE_NOT_BRIDGED,
						"installed temperature " + probeTemperature + " into the host container but"
								+ " Biome.getBaseTemperature() answered " + seenTemperature
								+ "; the game does not read where this module writes");
			}

			if (biome.hasPrecipitation() != probePrecipitation) {
				throw new Refusal(RefusalReason.PRECIPITATION_NOT_BRIDGED,
						"installed hasPrecipitation=" + probePrecipitation + " into the host container but"
								+ " Biome.hasPrecipitation() answered " + biome.hasPrecipitation());
			}

			Biome.ClimateSettings seen = biome.getModifiedClimateSettings();

			if (!seen.equals(probe)) {
				throw new Refusal(RefusalReason.MODIFIED_CLIMATE_SETTINGS_NOT_BRIDGED,
						"installed " + probe + " into the host container but"
								+ " Biome.getModifiedClimateSettings() answered " + seen);
			}
		} finally {
			// Restore even when a check refused, so the probe cannot leak into the world.
			BiomeWeatherBridge.install(info, current, before);
		}

		float restoredTemperature = biome.getBaseTemperature();

		if (Float.compare(restoredTemperature, before.temperature()) != 0
				|| !biome.getModifiedClimateSettings().equals(before)) {
			throw new Refusal(RefusalReason.RESTORE_FAILED,
					"probe restore did not read back: expected " + before + " but getBaseTemperature()="
							+ restoredTemperature + " and getModifiedClimateSettings()="
							+ biome.getModifiedClimateSettings());
		}

		verified = true;
		LOGGER.info("Biome weather bridge verified on {}: installed probe read back through"
				+ " getBaseTemperature(), hasPrecipitation() and getModifiedClimateSettings()", biome);
	}
}
