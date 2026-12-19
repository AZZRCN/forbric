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

package net.fabricmc.fabric.mixin.resource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.world.flag.FeatureFlagSet;

import net.fabricmc.fabric.api.resource.v1.DataResourceStore;
import net.fabricmc.fabric.impl.resource.DataResourceStoreImpl;
import net.fabricmc.fabric.impl.resource.FabricDataResourceStoreHolder;
import net.fabricmc.fabric.impl.resource.SetupMarkerResourceReloader;

@Mixin(ReloadableServerResources.class)
public class ReloadableServerResourcesMixin implements FabricDataResourceStoreHolder {
	/**
	 * {@code null} until first use.
	 *
	 * <h2>Why this field has no initialiser, and why that is a design decision</h2>
	 *
	 * <p>Upstream declares this as
	 * {@code @Unique private final DataResourceStore.Mutable dataResourceStore = new DataResourceStoreImpl()}.
	 * <b>This module deliberately does not.</b> A {@code @Unique} INSTANCE field initialiser of a
	 * mixin is SILENTLY DROPPED on this host when the target is a Minecraft class on the transform
	 * path - the field is merged, the initialiser is never written, the log stays clean
	 * ({@code probe/evidence/UNIQUE-FIELD-INITIALISER-DETECTION-2026-10-06.md}). The measured
	 * instance is {@code PackMixin.parentsPredicate}, which is the field that takes client startup
	 * down with a {@code NullPointerException}; this one is the same shape on the same transform
	 * path, and it is repaired the same way rather than left to be found later as a second silent
	 * {@code null}.
	 *
	 * <p>The store is created on first use rather than in a constructor-inject. A constructor-inject
	 * would have to reproduce this class's single seven-argument private constructor exactly,
	 * including its wildcard generic parameters, and would fail the launch if that signature ever
	 * moved; the field is reachable only through {@link #fabric$getDataResourceStore()}, so "one
	 * store per instance, created at construction" and "one store per instance, created at first
	 * use" are not distinguishable by any observer.
	 */
	@Unique
	private DataResourceStore.Mutable dataResourceStore;

	@ModifyArg(
			method = "lambda$loadResources$2",
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/server/packs/resources/SimpleReloadInstance;create(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/concurrent/Executor;Ljava/util/concurrent/CompletableFuture;Z)Lnet/minecraft/server/packs/resources/ReloadInstance;"
			)
	)
	private static List<PreparableReloadListener> onSetupDataReloaders(
			List<PreparableReloadListener> reloaders,
			@Local(argsOnly = true) ReloadableServerRegistries.LoadResult loadResult,
			@Local(argsOnly = true) FeatureFlagSet featureSet,
			@Local(name = "result") ReloadableServerResources result
	) {
		var list = new ArrayList<>(reloaders);
		list.addFirst(
				new SetupMarkerResourceReloader(
						result,
						loadResult.lookupWithUpdatedTags(),
						featureSet
				)
		);
		return Collections.unmodifiableList(list);
	}

	@Override
	public DataResourceStore.Mutable fabric$getDataResourceStore() {
		DataResourceStore.Mutable store = this.dataResourceStore;

		if (store == null) {
			store = new DataResourceStoreImpl();
			this.dataResourceStore = store;
		}

		return store;
	}
}
