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

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.world.level.biome.Biome;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo.BiomeInfo;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;

/**
 * Holds the weather components Fabric modified until the NeoForge host has finished building its own
 * modified biome record, then commits them into that record.
 *
 * <h2>Why the commit cannot happen when the setter is called</h2>
 * Fabric's modifications are applied from {@code MinecraftServer.<init>} (this module's
 * {@code MinecraftServerMixin}). NeoForge applies its data-pack biome modifiers later, inside
 * {@code ServerLifecycleHooks.handleServerAboutToStart()}:
 *
 * <pre>{@code
 * // neoforge/.../server/ServerLifecycleHooks.java:102-107
 * public static void handleServerAboutToStart(final MinecraftServer server) {
 *     ...
 *     runModifiers(server);
 *     NeoForge.EVENT_BUS.post(new ServerAboutToStartEvent(server));
 * }
 * }</pre>
 *
 * <p>and {@code runModifiers} builds every biome's record from the <em>original</em> info:
 *
 * <pre>{@code
 * // neoforge/.../server/ServerLifecycleHooks.java:233-235
 * ensureProperSync(
 *         biome.modifiableBiomeInfo()
 *                 .applyBiomeModifiers(biomeHolder, biomeModifiers, registries),
 *         biomeHolder, biomeRegistry);
 * }</pre>
 *
 * <p>Writing the record before that pass would either be overwritten by the pass (the pass copies
 * {@code getOriginalBiomeInfo()}) or, if it set the record itself, make the pass's
 * {@code modifiedBiomeInfo != null} early return skip NeoForge's modifiers. Both are silent
 * approximations, so the weather values wait.
 *
 * <h2>Why the commit hangs off {@code ServerAboutToStartEvent}</h2>
 * That event is posted at the exact moment the bridge needs: after {@code runModifiers} has built
 * every biome's record, and before the server loads the level. On the dedicated, integrated and game
 * test servers alike the call order is
 * {@code handleServerAboutToStart(this)} then {@code this.loadLevel()}
 * ({@code DedicatedServer.java:246-248}, {@code IntegratedServer.java:106-107},
 * {@code GameTestServer.java:184-185}). Committing any later - e.g. after
 * {@code MinecraftServer.initServer()} returns - would let {@code loadLevel}'s initial chunk
 * generation, initial spawn selection and snow/ice placement read the old temperature, and the
 * {@code Biome.temperatureCache} would then keep those stale values per sampled position. This is a
 * public NeoForge listener, not a mixin: the module adds no mixin of its own.
 *
 * <p>{@link EventPriority#HIGHEST} is used so the commit runs before ordinary
 * {@code ServerAboutToStartEvent} listeners, which is as close as this host allows to Fabric's
 * "modifications are already applied by the time the server is about to start".
 *
 * <h2>Why an overlay instead of a whole {@code ClimateSettings} captured at set time</h2>
 * Each setter records only the component it owns. At commit time the overlay is applied on top of
 * whatever the host produced, so (a) the four setters stay independent and order-insensitive, with
 * the last write per component winning exactly as the field-replacement version behaved, and (b) a
 * NeoForge data-pack modifier's changes to components Fabric did not touch survive.
 */
public final class PendingBiomeWeather {
	private static final Logger LOGGER = LoggerFactory.getLogger(PendingBiomeWeather.class);

	private static final Object LOCK = new Object();
	private static final Map<Biome, Overlay> PENDING = new IdentityHashMap<>();

	static {
		// Registered on first use of this class, which is the first weather setter call inside
		// MinecraftServer.<init> - before the host posts ServerAboutToStartEvent.
		NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, ServerAboutToStartEvent.class,
				event -> commitAll());
	}

	private PendingBiomeWeather() {
	}

	static void enqueue(Biome biome, Overlay overlay) {
		synchronized (LOCK) {
			PENDING.put(biome, overlay);
		}
	}

	/**
	 * Applies every recorded overlay to the host's container. Called from the
	 * {@code ServerAboutToStartEvent} listener registered in this class's static initialiser, i.e.
	 * after NeoForge's biome-modifier pass and before {@code loadLevel()}.
	 */
	static void commitAll() {
		final List<Map.Entry<Biome, Overlay>> work;

		synchronized (LOCK) {
			if (PENDING.isEmpty()) {
				return;
			}

			work = new ArrayList<>(PENDING.entrySet());
			PENDING.clear();
		}

		for (Map.Entry<Biome, Overlay> entry : work) {
			Biome biome = entry.getKey();
			Overlay overlay = entry.getValue();

			// The host must have built a modified record already. If it has not, installing one would
			// suppress NeoForge's own biome modifiers: a named refusal, not a silent win.
			BiomeWeatherGuard.requireModifierPassApplied(biome);
			// Prove, once, through the host's consumer getters, that a write to the container is seen.
			BiomeWeatherGuard.verifyHostOnFirstUse(biome);

			ModifiableBiomeInfo info = biome.modifiableBiomeInfo();
			BiomeInfo current = info.get();
			Biome.ClimateSettings merged = overlay.merge(current.climateSettings());

			BiomeWeatherBridge.install(info, current, merged);
		}

		LOGGER.info("Committed Fabric biome weather for {} biome(s) into NeoForge's ModifiableBiomeInfo", work.size());
	}

	/**
	 * The components Fabric's weather setters were called with. A component whose {@code ...Set} flag
	 * is false is taken from the host's record at commit time.
	 */
	static final class Overlay {
		private boolean hasPrecipitationSet;
		private boolean hasPrecipitation;

		private boolean temperatureSet;
		private float temperature;

		private boolean temperatureModifierSet;
		private Biome.TemperatureModifier temperatureModifier;

		private boolean downfallSet;
		private float downfall;

		void setPrecipitation(boolean value) {
			this.hasPrecipitationSet = true;
			this.hasPrecipitation = value;
		}

		void setTemperature(float value) {
			this.temperatureSet = true;
			this.temperature = value;
		}

		void setTemperatureModifier(Biome.TemperatureModifier value) {
			this.temperatureModifierSet = true;
			this.temperatureModifier = value;
		}

		void setDownfall(float value) {
			this.downfallSet = true;
			this.downfall = value;
		}

		boolean isEmpty() {
			return !hasPrecipitationSet && !temperatureSet && !temperatureModifierSet && !downfallSet;
		}

		Biome.ClimateSettings merge(Biome.ClimateSettings base) {
			return new Biome.ClimateSettings(
					hasPrecipitationSet ? hasPrecipitation : base.hasPrecipitation(),
					temperatureSet ? temperature : base.temperature(),
					temperatureModifierSet ? temperatureModifier : base.temperatureModifier(),
					downfallSet ? downfall : base.downfall());
		}
	}
}
