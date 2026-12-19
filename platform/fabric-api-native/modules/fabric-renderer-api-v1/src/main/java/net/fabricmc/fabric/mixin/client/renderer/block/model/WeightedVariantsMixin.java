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

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.WeightedVariants;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;

/**
 * Two of upstream's four declarations are DELETED here, and the deletion is measured.
 *
 * <p>NeoForge's own patch adds these to {@code WeightedVariants} itself
 * ({@code WeightedVariants.java.patch}), with bodies that are the same calls:
 *
 * <pre>
 *   createGeometryKey  Neo: this.list.getRandomOrThrow(random).createGeometryKey(level, pos, state, random)
 *                      up:  list.getRandomOrThrow(random).createGeometryKey(level, pos, state, random)
 *   particleMaterial   Neo: this.list.unwrap().getFirst().value().particleMaterial(level, pos, state)
 *                      up:  list.unwrap().getFirst().value().particleMaterial(level, pos, state)
 * </pre>
 *
 * <p>Identical, so both are OBSOLETED rather than overwritten. Keeping them would make Mixin treat them
 * as overwrites of methods the target CLASS declares, which upstream's own config
 * ({@code "overwrites": {"requireAnnotations": true}}) refuses without {@code @Overwrite} - and
 * {@code @Overwrite} here would be the §7.1.20 shape for no gain, since the host already has the body.
 * That refusal is what produced the black screen and the missing main menu; see
 * {@code SingleVariantMixin} for the verbatim log line.
 *
 * <p>The two that REMAIN do not collide: NeoForge adds the three-argument
 * {@code materialFlags(level,pos,state)}, and {@code emitQuads} is not added by NeoForge at all
 * (checked across all 850 patches: {@code ^+.*emitQuads(} matches nothing).
 */
@Mixin(WeightedVariants.class)
abstract class WeightedVariantsMixin implements BlockStateModel {
	@Shadow
	@Final
	private WeightedList<BlockStateModel> list;

	@Override
	public void emitQuads(QuadEmitter emitter, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Predicate<@Nullable Direction> cullTest) {
		list.getRandomOrThrow(random).emitQuads(emitter,
				level, pos, state, random, cullTest);
	}

	@Override
	@BakedQuad.MaterialFlags
	public int materialFlags(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random) {
		return list.getRandomOrThrow(random).materialFlags(level, pos, state, random);
	}
}
