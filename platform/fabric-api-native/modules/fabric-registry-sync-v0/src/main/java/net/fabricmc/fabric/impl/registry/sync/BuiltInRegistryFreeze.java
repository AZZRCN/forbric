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

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;

import net.fabricmc.fabric.mixin.registry.sync.MappedRegistryAccessor;

/**
 * Whether the host has ALREADY frozen the built-in registries — the state that used to decide whether
 * this module's {@code MinecraftMixin}/{@code MainMixin} call to
 * {@code BuiltInRegistries.bootStrap()} is the first one or a fatal second one.
 *
 * <h2>The crash this exists for, and the measurement behind the answer</h2>
 *
 * <p>Upstream's client mixin calls {@code BuiltInRegistries.bootStrap()} at
 * {@code Minecraft.<init>} offset <b>541</b> (the {@code Thread.currentThread()} call, immediately
 * before {@code gameThread} is stored), and its server mixin calls it from
 * {@code Main.main} offset <b>315</b>. {@code BuiltInRegistries.bootStrap()} is
 * {@code createContents(); freeze(); validate(REGISTRY);} and <b>{@code freeze()} is not
 * idempotent</b>: it iterates {@code BuiltInRegistries.REGISTRY} and calls
 * {@code bindBootstrappedTagsToEmpty(registry)} — i.e. {@code MappedRegistry.bindAllTagsToEmpty()},
 * which begins with {@code validateWrite()} — and then {@code Registry.freeze()} on each. On a
 * registry that is already frozen the first of those throws
 * {@code IllegalStateException("Registry is already frozen")}.
 *
 * <p>The two entry points are NOT symmetric on this host, and that asymmetry is the whole finding:
 *
 * <ul>
 *   <li><b>Server.</b> {@code net.minecraft.server.Main.main}: {@code Bootstrap.bootStrap()} at
 *       offset <b>309</b>, this module's injection point at <b>315</b>, NeoForge's mod loading
 *       ({@code ServerModLoader.load}) at <b>339</b>. The built-ins are <b>not</b> frozen yet, so
 *       upstream's call is the first one and must stay.</li>
 *   <li><b>Client.</b> {@code net.minecraft.client.main.Main.main}: the {@code Runnable} wrapping
 *       {@code Bootstrap.bootStrap()} is built at offset <b>781</b> and run by
 *       {@code BackgroundWaiter.runAndTick} at <b>791</b>; {@code ClientModLoader.begin()} runs at
 *       <b>809</b>; {@code new Minecraft(...)} is at <b>1607</b>/<b>1613</b>. So by the time this
 *       module's client injection point runs, NeoForge has already frozen the built-ins inside
 *       {@code ClientModLoader.begin()} → {@code CommonModLoader.lambda$begin$0()} →
 *       {@code GameData.unfreezeData(); GameData.postRegisterEvents(); GameData.freezeData();}, and
 *       upstream's call is a fatal second one.</li>
 * </ul>
 *
 * <p><b>And it is not merely "the same thing twice" — it is the same two operations on the same
 * set.</b> Measured with {@code javap -p -c}: {@code GameData.lambda$freezeData$0(Registry)} is
 * {@code registry instanceof MappedRegistry}, and {@code GameData.lambda$freezeData$1(Registry)} is
 * {@code MappedRegistry.bindAllTagsToEmpty(); MappedRegistry.freeze();} — exactly what
 * {@code BuiltInRegistries.freeze()} does to every registry in {@code BuiltInRegistries.REGISTRY}.
 * So when this method answers {@code true}, {@code freeze()} has nothing left to do.
 *
 * <p>That is why {@code BuiltInRegistriesMixin} cancels {@code freeze()} when this returns
 * {@code true}, rather than this module skipping the whole {@code bootStrap()} call: the other two
 * steps of {@code bootStrap()} — {@code createContents()} (already idempotent through the same
 * mixin) and {@code validate(REGISTRY)} (a diagnostic that logs empty registries) — still run, and
 * upstream's own handler code is left byte-for-byte as upstream wrote it.
 */
public final class BuiltInRegistryFreeze {
	private BuiltInRegistryFreeze() {
	}

	/**
	 * Whether every {@link MappedRegistry} in {@code BuiltInRegistries.REGISTRY} already reports
	 * frozen — the exact condition under which {@code BuiltInRegistries.freeze()} has nothing left to
	 * do.
	 *
	 * <p>The set is the HOST's own: the same registry-of-registries NeoForge's
	 * {@code GameData.freezeData()} walks and the same {@code instanceof MappedRegistry} filter it
	 * applies. Nothing is restated here, so a registry added by a mod is covered automatically.
	 *
	 * @return true when at least one MappedRegistry was seen and all of them are frozen
	 */
	public static boolean alreadyFrozen() {
		boolean seen = false;

		for (Registry<?> registry : BuiltInRegistries.REGISTRY) {
			if (registry instanceof MappedRegistry<?> mapped) {
				seen = true;

				if (!((MappedRegistryAccessor) (Object) mapped).isFrozen()) {
					return false;
				}
			}
		}

		return seen;
	}
}
