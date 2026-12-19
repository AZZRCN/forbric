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

package net.fabricmc.fabric.mixin.registry.sync;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.registries.BuiltInRegistries;

import net.fabricmc.fabric.impl.registry.sync.BuiltInRegistryFreeze;

/**
 * Makes the two halves of {@code BuiltInRegistries.bootStrap()} safe to reach twice, which this
 * module needs because its client and server entry points are NOT symmetric on this host.
 *
 * <p>{@code bootStrap()} is {@code createContents(); freeze(); validate(REGISTRY);}.
 *
 * <ul>
 *   <li>{@code createContents()} - upstream's own injection below already cancels the second and later
 *       calls, because upstream's {@code BootstrapMixin} redirects {@code Bootstrap.bootStrap()}'s call
 *       to it and the client reaches it again from {@code Minecraft.<init>}.</li>
 *   <li>{@code freeze()} - <b>the one that was missing</b>, and the reason a client launch aborted with
 *       {@code IllegalStateException: Registry is already frozen} out of
 *       {@code MappedRegistry.validateWrite} before any Forbric entrypoint had run. It is cancelled
 *       when the host has already done the identical work; see {@link BuiltInRegistryFreeze} for the
 *       offsets and for the two {@code javap}-measured {@code GameData} lambdas that make "identical"
 *       a fact rather than a guess.</li>
 *   <li>{@code validate(REGISTRY)} - untouched, so the empty-registry diagnostic still runs.</li>
 * </ul>
 *
 * <p><b>The descriptor is pinned</b> ({@code freeze()V}, not the bare name {@code freeze}), because
 * this module has already been bitten once by a bare-name selector: {@code MappedRegistryMixin}'s
 * {@code @Inject(method = "register")} made Mixin's {@code Quantifier.DEFAULT} pick one of two
 * overloads, which Forbric's own mixin-layout preflight reported as an injector that applies cleanly
 * and does nothing.
 */
@Mixin(BuiltInRegistries.class)
public class BuiltInRegistriesMixin {
	@Unique
	private static boolean hasInitialised = false;

	@Inject(method = "createContents", at = @At("HEAD"), cancellable = true)
	private static void init(CallbackInfo ci) {
		if (hasInitialised) {
			ci.cancel();
		}

		hasInitialised = true;
	}

	/**
	 * Cancels the freeze when the host already did it.
	 *
	 * <p>Not a "skip the call" shortcut: when {@link BuiltInRegistryFreeze#alreadyFrozen()} is true,
	 * NeoForge has already run {@code MappedRegistry.bindAllTagsToEmpty()} and
	 * {@code MappedRegistry.freeze()} on every registry in {@code BuiltInRegistries.REGISTRY} - the
	 * same two calls on the same set - so this method has no remaining work. When it is false (the
	 * dedicated server's order: {@code Main.main} offset 315, ahead of mod loading at 339) the freeze
	 * runs exactly as upstream's design intended.
	 */
	@Inject(method = "freeze()V", at = @At("HEAD"), cancellable = true)
	private static void fabric_skipIfAlreadyFrozen(CallbackInfo ci) {
		if (BuiltInRegistryFreeze.alreadyFrozen()) {
			ci.cancel();
		}
	}
}
