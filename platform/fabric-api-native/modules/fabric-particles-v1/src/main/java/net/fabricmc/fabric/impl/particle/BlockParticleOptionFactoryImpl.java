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

package net.fabricmc.fabric.impl.particle;

import org.jspecify.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Upstream's factory, retargeted onto the host's own three-argument constructor.
 *
 * <p>Upstream's body was
 * <pre>BlockParticleOption effect = new BlockParticleOption(type, blockState);
 * ((BlockParticleOptionExtension) effect).fabric_setBlockPos(blockPos);
 * return effect;</pre>
 * The deployed game already has
 * {@code BlockParticleOption(ParticleType, BlockState, BlockPos)} (measured with {@code javap -p -s}),
 * so the two steps collapse into one call. This is not a re-invention: it is the same constructor
 * call the host's own patch emits at {@code Entity.spawnSprintParticle} and at
 * {@code LivingEntity.checkFallDamage}, so an option built by a mod through
 * {@link net.fabricmc.fabric.api.particle.v1.FabricBlockParticleOption#create} is byte-for-byte the
 * same shape as one the game builds for itself.
 */
public final class BlockParticleOptionFactoryImpl {
	private BlockParticleOptionFactoryImpl() {
	}

	public static BlockParticleOption create(ParticleType<BlockParticleOption> type, BlockState blockState, @Nullable BlockPos blockPos) {
		return new BlockParticleOption(type, blockState, blockPos);
	}
}
