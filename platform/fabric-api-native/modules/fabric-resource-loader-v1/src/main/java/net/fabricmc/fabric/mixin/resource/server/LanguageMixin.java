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

package net.fabricmc.fabric.mixin.resource.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.BiConsumer;

import com.google.gson.JsonParseException;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import net.fabricmc.fabric.impl.resource.ServerLanguageUtil;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.neoforged.neoforge.server.LanguageHook;

@Mixin(Language.class)
class LanguageMixin {
	@Shadow
	@Final
	private static Logger LOGGER;

	/**
	 * Merges every mod's {@code assets/<namespace>/lang/<default>.json} into the map
	 * {@link Language#loadDefault()} is about to build a {@link Language} from.
	 *
	 * <h2>Why this is {@code LanguageHook.captureLanguageMap} and not upstream's {@code Map.copyOf}</h2>
	 *
	 * <p>Upstream redirects {@code Map.copyOf(Map)} inside {@code loadDefault}. MEASURED on the deployed
	 * {@code minecraft-patched-26.2.0.88.jar}, {@code javap -p -c}: {@code loadDefault} contains NO
	 * {@code Map.copyOf} call at all, and the host's preflight agrees -
	 * {@code FORBRIC_MIXIN_LAYOUT FATAL ... method [loadDefault] ... matches=0 ... reason: the instruction
	 * this injector selects does not exist}. NeoForge replaced that copy with its own
	 * {@code net.neoforged.neoforge.server.LanguageHook.captureLanguageMap(Map, Map)} at offset 59, called
	 * with the same map (local 1) that is then handed to the anonymous {@code Language$1}
	 * constructor at offset 70. The map upstream wanted to add to still exists and is still the map the
	 * {@link Language} reads from; only the call that consumes it changed.
	 *
	 * <p>So the redirect is REPRODUCED at the host's own consumption point, mutating the same map and
	 * then forwarding to the host hook, which is why this is a {@code @Redirect} that re-calls its target
	 * rather than a dropped injector. The observable effect is upstream's: on a dedicated server, mod
	 * translation keys resolve from the mods' own language files. The host hook still runs, in the same
	 * position, with the same two arguments. NeoForge also loads mod languages itself
	 * ({@code LanguageHook.loadModLanguages(MinecraftServer)}), so the two agree rather than conflict -
	 * but that is an observation about the host, not a reason to drop upstream's injector, because
	 * NeoForge's own pass runs later and this module does not get to assume its content.
	 */
	@Redirect(method = "loadDefault", at = @At(value = "INVOKE", target = "Lnet/neoforged/neoforge/server/LanguageHook;captureLanguageMap(Ljava/util/Map;Ljava/util/Map;)V"))
	private static void create(Map<String, String> map, Map<String, Component> componentMap) {
		for (Path path : ServerLanguageUtil.getModLanguageFiles()) {
			loadFromPath(path, map::put);
		}

		LanguageHook.captureLanguageMap(map, componentMap);
	}

	/**
	 * Reads a vanilla language file from the {@code minecraft} {@link ModContainer} rather than from the
	 * class loader, so that the resource is read from the same mounted tree as everything else.
	 *
	 * <h2>Why this targets the three-argument {@code parseTranslations}</h2>
	 *
	 * <p>Upstream targets {@code parseTranslations(Ljava/util/function/BiConsumer;Ljava/lang/String;)V}.
	 * MEASURED on the deployed jar, {@code javap -p -c}: that two-argument overload is now a two-instruction
	 * forwarder - {@code invokedynamic} to build a no-op component consumer, then
	 * {@code invokestatic parseTranslations(BiConsumer, BiConsumer, String)}. It contains no
	 * {@code Class.getResourceAsStream} call at all, which is why the host's preflight reported
	 * {@code matches=0} for it. The body, and with it the
	 * {@code Class.getResourceAsStream(String)} call, lives in the three-argument overload at offsets 0-3.
	 *
	 * <p>The injector is therefore REPRODUCED at the overload that now holds the call, which covers
	 * strictly more than upstream's did: {@code loadDefault} calls the three-argument overload directly
	 * (offset 46 of {@code loadDefault}) and the two-argument overload forwards to it, so every path that
	 * reached upstream's redirect still reaches this one. The handler's own signature is unchanged.
	 */
	@Redirect(method = "parseTranslations(Ljava/util/function/BiConsumer;Ljava/util/function/BiConsumer;Ljava/lang/String;)V", at = @At(value = "INVOKE", target = "Ljava/lang/Class;getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;"))
	private static InputStream readCorrectVanillaResource(Class instance, String path) throws IOException {
		ModContainer mod = FabricLoader.getInstance().getModContainer("minecraft").orElseThrow();
		Path langPath = mod.findPath(path).orElse(null);

		if (langPath == null) {
			throw new IOException("Could not read %s from minecraft ModContainer".formatted(path));
		} else {
			return Files.newInputStream(langPath);
		}
	}

	@Unique
	private static void loadFromPath(Path path, BiConsumer<String, String> entryConsumer) {
		try (InputStream stream = Files.newInputStream(path)) {
			LOGGER.debug("Loading translations from {}", path);
			loadFromJson(stream, entryConsumer);
		} catch (JsonParseException | IOException e) {
			LOGGER.error("Couldn't read strings from {}", path, e);
		}
	}

	@Shadow
	public static void loadFromJson(InputStream inputStream, BiConsumer<String, String> entryConsumer) {
	}
}
