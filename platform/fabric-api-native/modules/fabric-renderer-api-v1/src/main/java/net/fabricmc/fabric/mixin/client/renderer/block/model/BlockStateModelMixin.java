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

import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.client.renderer.v1.model.FabricBlockStateModel;

/**
 * The interface mixin that makes {@link BlockStateModel} a {@link FabricBlockStateModel}.
 *
 * <p>Upstream's source is the empty body: on Fabric, adding the interface is the whole change.
 *
 * <h2>Why this module declares two of Fabric's own default methods concretely</h2>
 *
 * <p>On this host {@link BlockStateModel} already extends
 * {@code net.neoforged.neoforge.client.extensions.BlockStateModelExtension}, and that interface
 * declares <b>two methods with the same name and the same descriptor</b> as Fabric's:
 *
 * <pre>
 *   BlockStateModelExtension.createGeometryKey(BlockAndTintGetter, BlockPos, BlockState, RandomSource) : Object
 *   BlockStateModelExtension.particleMaterial(BlockAndTintGetter, BlockPos, BlockState)            : Material$Baked
 * </pre>
 *
 * <p>They are the same collaboration in both directions, so this is not a coincidence and not a
 * conflict of meaning - measured with {@code javap -p -c}, NeoForge's {@code createGeometryKey}
 * returns {@code null} and its {@code particleMaterial} delegates to the no-argument method, which
 * is character for character what Fabric's two defaults do. But the JVM has no notion of "same
 * meaning": two unrelated maximally-specific {@code default}s for one signature are not a warning,
 * the class still loads and every member-level check still passes, and the <b>first call throws
 * {@code IncompatibleClassChangeError}</b>. javac says so at the class declaration instead, which is
 * how this was found: {@code types BlockStateModelExtension and FabricBlockStateModel are
 * incompatible} at {@code SingleVariantMixin:41}.
 *
 * <p>Declaring them here, on the interface every implementor inherits from, resolves it once for
 * every model in the game rather than once per model class, and changes no answer: each
 * declaration forwards to Fabric's own default, which is the same answer NeoForge's default gave.
 * The other three methods do <b>not</b> collide and are deliberately left alone -
 * {@code materialFlags} is 3-ary in NeoForge and 4-ary in Fabric, and {@code hasMaterialFlag} is
 * 4-ary against 5-ary, so NeoForge's call sites and Fabric's call sites each reach their own.
 */
@Mixin(BlockStateModel.class)
interface BlockStateModelMixin extends FabricBlockStateModel {
	@Override
	default Object createGeometryKey(BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random) {
		return FabricBlockStateModel.super.createGeometryKey(level, pos, state, random);
	}

	@Override
	default Material.Baked particleMaterial(BlockAndTintGetter level, BlockPos pos, BlockState state) {
		return FabricBlockStateModel.super.particleMaterial(level, pos, state);
	}
}
