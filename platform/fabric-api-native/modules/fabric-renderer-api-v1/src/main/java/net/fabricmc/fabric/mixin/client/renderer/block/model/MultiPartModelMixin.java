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

import java.util.List;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.multipart.MultiPartModel;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;

/**
 * Two of upstream's four declarations are DELETED here, and each deletion is a measurement.
 *
 * <h2>particleMaterial - identical, so OBSOLETED</h2>
 *
 * <p>NeoForge's patch adds it to {@code MultiPartModel} itself:
 * {@code this.shared.selectors.getFirst().model.particleMaterial(level, pos, state)}. Upstream's body
 * reaches the same object the long way, through the accessor it makes accessible with the class
 * tweaker: {@code ((MultiPartModelSharedBakedStateAccessor) (Object) shared).getSelectors()
 * .getFirst().model().particleMaterial(level, pos, state)}. Same selectors, same first, same model -
 * the host's own field read is the shorter spelling of the same call. OBSOLETED.
 *
 * <h2>createGeometryKey - NOT identical, and that is why @Overwrite is refused here</h2>
 *
 * <p>NeoForge's patch adds it with upstream's algorithm - same loop, same {@code random.setSeed(seed)},
 * same null propagation - but its multi-key case returns {@code new GeometryKey(subKeys, this)}, a
 * private record carrying the MODEL, where upstream returns its own
 * {@code record Key(List<Object> subkeys)} carrying only the sub-keys. Those are different
 * {@code equals}/{@code hashCode} pairs.
 *
 * <p>So a clause exists, and the honest move is to keep the HOST's answer: NeoForge's key can never
 * conflate two different multi-part models, while upstream's can. Deleting this declaration therefore
 * keeps a strictly safer key, and the only consequence is fewer geometry-cache hits - never a wrong
 * picture. {@code @Overwrite} would have replaced the safer key with the weaker one, silently, which is
 * exactly the shape README section 7.1.20 forbids and which this module does not use anywhere.
 *
 * <p>Also checked: {@code emitQuads} is not added by NeoForge in any of the 850 patches, so it stays;
 * NeoForge's {@code materialFlags} is three-argument against this module's four, so they do not collide.
 */
@Mixin(MultiPartModel.class)
abstract class MultiPartModelMixin implements BlockStateModel {
	@Shadow
	@Final
	private MultiPartModel.SharedBakedState shared;

	@Shadow
	@Final
	private BlockState blockState;

	@Shadow
	@Nullable
	private List<BlockStateModel> models;

	@Override
	public void emitQuads(QuadEmitter emitter, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Predicate<@Nullable Direction> cullTest) {
		if (models == null) {
			models = shared.selectModels(this.blockState);
		}

		long seed = random.nextLong();

		for (BlockStateModel model : models) {
			random.setSeed(seed);
			model.emitQuads(emitter,
					level, pos, state, random, cullTest);
		}
	}

	@Override
	@BakedQuad.MaterialFlags
	public int materialFlags(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random) {
		if (models == null) {
			models = shared.selectModels(this.blockState);
		}

		long seed = random.nextLong();
		@BakedQuad.MaterialFlags int flags = 0;

		for (BlockStateModel model : models) {
			random.setSeed(seed);
			flags |= model.materialFlags(level, pos, state, random);
		}

		return flags;
	}
}
