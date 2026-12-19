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

package net.fabricmc.fabric.mixin.datagen.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.data.models.BlockModelGenerators;
import net.minecraft.client.data.models.ItemModelGenerators;
import net.minecraft.client.data.models.ModelProvider;
import net.minecraft.data.PackOutput;

import net.fabricmc.fabric.api.client.datagen.v1.provider.FabricModelProvider;
import net.fabricmc.fabric.api.datagen.v1.FabricPackOutput;
import net.fabricmc.fabric.impl.datagen.client.FabricItemAssetDefinitions;
import net.fabricmc.fabric.impl.datagen.client.FabricModelProviderDefinitions;

@Mixin(ModelProvider.class)
public class ModelProviderMixin {
	@Unique
	private FabricPackOutput fabricPackOutput;

	@Inject(method = "<init>(Lnet/minecraft/data/PackOutput;Ljava/lang/String;)V", at = @At("RETURN"))
	public void init(PackOutput output, String modId, CallbackInfo ci) {
		if (output instanceof FabricPackOutput fabricPackOutput) {
			this.fabricPackOutput = fabricPackOutput;
		}
	}

	/*
	 * NeoForge moved the two generator calls out of run(CachedOutput) into this extension point.
	 * Keep Fabric's provider semantics by wrapping the calls where the host now makes them.
	 */
	@WrapOperation(method = "registerModels", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/data/models/BlockModelGenerators;run()V"))
	private void registerBlockStateModels(BlockModelGenerators instance, Operation<Void> original) {
		if (((Object) this) instanceof FabricModelProvider fabricModelProvider) {
			fabricModelProvider.generateBlockStateModels(instance);
		} else {
			// Fallback to the vanilla registration when not a fabric provider
			original.call(instance);
		}
	}

	@WrapOperation(method = "registerModels", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/data/models/ItemModelGenerators;run()V"))
	private void registerItemModels(ItemModelGenerators instance, Operation<Void> original) {
		if (((Object) this) instanceof FabricModelProvider fabricModelProvider) {
			fabricModelProvider.generateItemModels(instance);
		} else {
			// Fallback to the vanilla registration when not a fabric provider
			original.call(instance);
		}
	}

	/*
	 * The collectors are now arguments of registerModels, not locals of run. They are reached
	 * through the generators' public outputs; the module's class tweaker already widens both
	 * fields, so this remains the same provider-to-collector bridge as upstream.
	 */
	@Inject(method = "registerModels", at = @At("HEAD"))
	private void setFabricPackOutput(BlockModelGenerators blockModels, ItemModelGenerators itemModels, CallbackInfo ci) {
		if (fabricPackOutput == null
				|| !(blockModels.blockStateOutput instanceof ModelProvider.BlockStateGeneratorCollector blockStateGenerators)
				|| !(itemModels.itemModelOutput instanceof ModelProvider.ItemInfoCollector itemInfoCollector)) {
			return;
		}

		((FabricModelProviderDefinitions) blockStateGenerators).setFabricPackOutput(fabricPackOutput);
		((FabricModelProviderDefinitions) itemInfoCollector).setFabricPackOutput(fabricPackOutput);
		((FabricItemAssetDefinitions) itemInfoCollector).fabric_setProcessedBlocks(blockStateGenerators.generators.keySet());
	}
}
