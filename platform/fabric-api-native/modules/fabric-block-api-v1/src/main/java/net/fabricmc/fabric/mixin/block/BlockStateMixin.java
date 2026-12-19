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
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.block.v1.FabricBlockState;

/**
 * The interface mixin that makes {@link BlockState} a {@link FabricBlockState}.
 *
 * <p>Upstream's body is empty: on Fabric, adding the interface is the whole change. This module adds
 * exactly one declaration, for the same measured reason as {@link BlockMixin} - and it is reported
 * separately by the census probe rather than inferred from the other one, because it is a
 * <b>different</b> NeoForge interface:
 *
 * <pre>
 *   CONFLICTING DEFAULTS : 1
 *     COLLISION net.minecraft.world.level.block.state.BlockState#(...)Lnet/minecraft/world/level/block/state/BlockState;
 *       inherited as DEFAULT from net.neoforged.neoforge.common.extensions.IBlockStateExtension
 * </pre>
 *
 * <p>The deployed {@code IBlockStateExtension.getAppearance} delegates to exactly the call Fabric's
 * default makes - {@code self().getBlock().getAppearance(self(), level, pos, side, sourceState,
 * sourcePos)} - so, as with {@code Block}, the declaration changes no answer and forwards to
 * Fabric's own default.
 *
 * <p>{@code FabricBlockState.getProvidedEnchantmentPower(BlockGetter, BlockPos)} does <b>not</b>
 * collide and is deliberately left as a default: the census reports it as "NOT PRESENT on target at
 * all", so there is only one default for that signature.
 */
@Mixin(BlockState.class)
public class BlockStateMixin implements FabricBlockState {
	@Override
	public BlockState getAppearance(BlockAndLightGetter level, BlockPos pos, Direction side,
			BlockState sourceState, BlockPos sourcePos) {
		return FabricBlockState.super.getAppearance(level, pos, side, sourceState, sourcePos);
	}
}
