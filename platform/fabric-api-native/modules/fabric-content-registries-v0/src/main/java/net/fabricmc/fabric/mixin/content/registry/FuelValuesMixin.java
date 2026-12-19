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

package net.fabricmc.fabric.mixin.content.registry;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.core.HolderLookup;
import net.minecraft.tags.TagKey;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.entity.FuelValues;

import net.fabricmc.fabric.api.registry.FuelValueEvents;
import net.fabricmc.fabric.impl.content.registry.FuelEventDispatch;

/**
 * Implements the invocation of {@link FuelValueEvents} callbacks.
 *
 * <h2>Where the events fire on this host</h2>
 *
 * <p>Upstream's mixin wraps {@code FuelValues.Builder.remove(TagKey)} inside
 * {@code vanillaBurnTimes(HolderLookup.Provider, FeatureFlagSet, int)}. The deployed host has
 * moved that call - and the whole builder population - into
 * {@code vanillaBurnTimes(FuelValues.Builder, int)}; the three-argument method now only creates
 * the builder and delegates. Targeting the three-argument method finds zero matches (measured),
 * so the events would never fire.
 *
 * <p>The events therefore fire around the {@code remove(TagKey)} call in the two-argument
 * method: {@code BUILD} immediately before it (after every vanilla {@code add}) and
 * {@code EXCLUSIONS} immediately after it. That is upstream's ordering, just at the host's own
 * instruction. The context's {@code HolderLookup.Provider} comes from the provider-carrying
 * three-argument frame through {@link FuelEventDispatch}, because the builder's own
 * {@code HolderLookup<Item>} cannot be widened back into a provider.
 */
@Mixin(FuelValues.class)
public abstract class FuelValuesMixin {
	/**
	 * Publishes the provider-carrying frame's context for the duration of the delegate call.
	 *
	 * <p>No listener runs here; this only makes {@link FuelValueEvents.Context} constructible
	 * at the point where the builder exists.
	 */
	@WrapOperation(
			method = "vanillaBurnTimes(Lnet/minecraft/core/HolderLookup$Provider;Lnet/minecraft/world/flag/FeatureFlagSet;I)Lnet/minecraft/world/level/block/entity/FuelValues;",
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/world/level/block/entity/FuelValues;vanillaBurnTimes(Lnet/minecraft/world/level/block/entity/FuelValues$Builder;I)Lnet/minecraft/world/level/block/entity/FuelValues;"
			),
			allow = 1
	)
	private static FuelValues forbric$withFuelContext(FuelValues.Builder builder, int baseSmeltTime, Operation<FuelValues> operation,
			@Local(argsOnly = true) HolderLookup.Provider registries,
			@Local(argsOnly = true) FeatureFlagSet enabledFeatures) {
		FuelEventDispatch.enter(registries, enabledFeatures, baseSmeltTime);

		try {
			return operation.call(builder, baseSmeltTime);
		} finally {
			FuelEventDispatch.exit();
		}
	}

	/**
	 * Fires both events around the host's own {@code Builder.remove(TagKey)} instruction.
	 *
	 * <p>If the builder frame was reached without a provider-carrying frame, vanilla behaviour
	 * is left untouched and the divergence is named once instead of inventing a context.
	 */
	@WrapOperation(
			method = "vanillaBurnTimes(Lnet/minecraft/world/level/block/entity/FuelValues$Builder;I)Lnet/minecraft/world/level/block/entity/FuelValues;",
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/world/level/block/entity/FuelValues$Builder;remove(Lnet/minecraft/tags/TagKey;)Lnet/minecraft/world/level/block/entity/FuelValues$Builder;"
			),
			allow = 1
	)
	private static FuelValues.Builder forbric$fireFuelEvents(FuelValues.Builder builder, TagKey<Item> tag, Operation<FuelValues.Builder> operation) {
		final FuelValueEvents.Context context = FuelEventDispatch.current();

		if (context == null) {
			FuelEventDispatch.reportMissingHandoff();
			return operation.call(builder, tag);
		}

		FuelEventDispatch.reportDispatch();
		FuelValueEvents.BUILD.invoker().build(builder, context);
		final FuelValues.Builder result = operation.call(builder, tag);
		FuelValueEvents.EXCLUSIONS.invoker().buildExclusions(builder, context);
		return result;
	}
}
