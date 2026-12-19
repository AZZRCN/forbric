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

package net.fabricmc.fabric.mixin.block;

import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndLightGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.block.v1.FabricBlock;

/**
 * The interface mixin that makes {@link Block} a {@link FabricBlock}.
 *
 * <p>Upstream's body is empty: on Fabric, adding the interface is the whole change. This module adds
 * exactly one declaration, and it is not a style choice.
 *
 * <h2>Why this module declares one of Fabric's own default methods concretely</h2>
 *
 * <p>On this host {@link Block} already implements
 * {@code net.neoforged.neoforge.common.extensions.IBlockExtension}, and that interface declares
 * {@code getAppearance(BlockState, BlockAndLightGetter, BlockPos, Direction, BlockState, BlockPos)}
 * with the <b>same name and the same descriptor</b> as {@link FabricBlock}. Measured rather than
 * argued: this module's own {@code DefaultCensus} probe (see {@code probe/analysis/block-api-v1/})
 * walks the <b>deployed</b> {@code minecraft-patched-26.2.0.88.jar} with {@code Class.getMethods} -
 * the resolution the JVM itself performs - and reports
 *
 * <pre>
 *   CONFLICTING DEFAULTS : 1
 *     COLLISION net.minecraft.world.level.block.Block#(...)Lnet/minecraft/world/level/block/state/BlockState;
 *       inherited as DEFAULT from net.neoforged.neoforge.common.extensions.IBlockExtension
 * </pre>
 *
 * <p>Two unrelated maximally-specific {@code default}s for one signature are not a warning: the
 * class loads, every member comparison passes, and the <b>first call throws
 * {@code IncompatibleClassChangeError}</b>. {@code FabricBlockState.getAppearance} - the entry point
 * every connected-texture model uses - delegates straight into this method, so this is the module's
 * most-used seam.
 *
 * <p>Declaring it concretely here resolves it for every block in the game rather than one class at a
 * time, and <b>changes no answer</b>: the deployed {@code IBlockExtension.getAppearance} is
 * {@code aload_1; areturn} (measured with {@code javap -p -c}), i.e. it returns the {@code state}
 * argument, which is character for character what {@link FabricBlock}'s default returns. The
 * declaration forwards to Fabric's own default so that a mod's override is reached through Fabric's
 * contract; where a mod does not override, the answer is the one NeoForge's default gave.
 *
 * <p>The compile-time half of the same resolution is the {@code resolveConflictingDefaults} entry in
 * this module's {@code module.json}, because this module's own sources are compiled against a
 * Minecraft in which the class tweaker's {@code Block += FabricBlock} has already happened.
 */
@Mixin(Block.class)
public class BlockMixin implements FabricBlock {
	@Override
	public BlockState getAppearance(BlockState state, BlockAndLightGetter blockAndLightGetter, BlockPos pos,
			Direction side, BlockState sourceState, BlockPos sourcePos) {
		return FabricBlock.super.getAppearance(state, blockAndLightGetter, pos, side, sourceState, sourcePos);
	}
}
