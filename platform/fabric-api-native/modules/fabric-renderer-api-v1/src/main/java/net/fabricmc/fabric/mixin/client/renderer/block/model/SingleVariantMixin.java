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

package net.fabricmc.fabric.mixin.client.renderer.block.model;

import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;

@Mixin(SingleVariant.class)
abstract class SingleVariantMixin implements BlockStateModel {
	@Shadow
	@Final
	private BlockStateModelPart model;

	// Not strictly necessary for FRAPI compatibility like other mixins, but saves a list allocation and some other
	// operations over this method's default impl.
	@Override
	public void emitQuads(QuadEmitter emitter, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Predicate<@Nullable Direction> cullTest) {
		final boolean cutoutLeaves = Minecraft.getInstance().options.cutoutLeaves().get();
		final boolean forceOpaque = ModelBlockRenderer.forceOpaque(cutoutLeaves, state);

		if (forceOpaque) {
			emitter.pushTransform(quad -> {
				quad.chunkLayer(ChunkSectionLayer.SOLID);
				return true;
			});
		}

		model.emitQuads(emitter, cullTest);

		if (forceOpaque) {
			emitter.popTransform();
		}
	}

	// createGeometryKey IS NOT DECLARED HERE, and its absence is measured rather than assumed.
	//
	// Upstream declares it as `return this;`. The deployed SingleVariant ALREADY DECLARES IT, because
	// NeoForge's own patch adds it - net/minecraft/client/renderer/block/dispatch/SingleVariant.java.patch:
	//
	//     @Override
	//     public Object createGeometryKey(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random) {
	//         return this;
	//     }
	//
	// i.e. the identical body. So this declaration is OBSOLETED, not overwritten: Mixin would treat it as
	// an overwrite of a method the target CLASS declares, and upstream's own config sets
	// "overwrites": {"requireAnnotations": true}, so Mixin refuses it without @Overwrite - which is how
	// this was found, on a live client:
	//   InvalidMixinException: createGeometryKey(...) cannot overwrite method in SingleVariant because
	//   @Overwrite is required by the parent configuration
	// followed by a black screen and no main menu, because SingleVariant then fails to transform.
	//
	// Adding @Overwrite was the obvious fix and it is the WRONG one: it is the shape README section
	// 7.1.20 exists to forbid, and it is unnecessary, because the host's body IS this body. Deleting the
	// declaration changes nothing and keeps @Overwrite out of this module entirely.
}
