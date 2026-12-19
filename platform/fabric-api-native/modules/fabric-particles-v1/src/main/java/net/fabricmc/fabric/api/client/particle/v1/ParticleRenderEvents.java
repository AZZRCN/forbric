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

package net.fabricmc.fabric.api.client.particle.v1;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events related to particle rendering.
 *
 * <p>Upstream's own text, verbatim. The one thing worth measuring before touching it is that this
 * event is reached from {@code net.fabricmc.fabric.mixin.client.particle.TerrainParticleMixin},
 * which is a <b>real injection into {@code TerrainParticle}'s constructor</b> and not a call
 * bridge: the host's constructor consults {@code BlockColors.getTintSource(BlockState, int)} inside
 * {@code <init>(...,BlockState,BlockPos)V}, and that is the call the mixin wraps. Returning
 * {@code false} makes the wrap return {@code null}, and the host's own
 * {@code if (tintSource != null)} guard then skips tinting - which is exactly upstream's semantics.
 */
public final class ParticleRenderEvents {
	private ParticleRenderEvents() {
	}

	/**
	 * An event that checks if a {@linkplain net.minecraft.client.particle.TerrainParticle terrain particle}
	 * can be tinted using the corresponding block's {@linkplain net.minecraft.client.color.block.BlockTintSource}.
	 *
	 * <p>The default return value of this event is {@code true}. If any callback returns {@code false} for a given call,
	 * further iteration will be canceled and the event invoker will return {@code false}.
	 */
	public static final Event<AllowTerrainParticleTint> ALLOW_TERRAIN_PARTICLE_TINT = EventFactory.createArrayBacked(
			AllowTerrainParticleTint.class, callbacks -> (state, level, pos) -> {
				for (AllowTerrainParticleTint callback : callbacks) {
					if (!callback.allowTerrainParticleTint(state, level, pos)) {
						return false;
					}
				}

				return true;
			});

	@FunctionalInterface
	public interface AllowTerrainParticleTint {
		/**
		 * Checks whether a {@linkplain net.minecraft.client.particle.TerrainParticle terrain particle} can be
		 * tinted using the corresponding block's {@linkplain net.minecraft.client.color.block.BlockTintSource}.
		 *
		 * @param state the block state that the particle represents
		 * @param level the level the particle is created in
		 * @param pos   the position of the particle
		 * @return {@code true} if block color tinting should be allowed, {@code false} otherwise
		 */
		boolean allowTerrainParticleTint(BlockState state, ClientLevel level, BlockPos pos);
	}
}
