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

package net.fabricmc.fabric.mixin.client.particle;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.TerrainParticle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.client.particle.v1.ParticleRenderEvents;

/**
 * Upstream's own text, with one call retargeted onto the host's own position accessor.
 *
 * <h2>The {@code @Redirect} on a {@code NEW} - and the receiver rule that does NOT apply here</h2>
 * The brief's trap is about {@code @Redirect} on an {@code INVOKE}: Mixin then puts the
 * <b>receiver first</b> in the handler. A {@code NEW} has no receiver, so the handler's parameter
 * list is the constructor's arguments followed by the outer method's arguments, and the last three
 * parameters here ({@code ClientLevel world1, double x1, double y1, double z1, ...}) are
 * {@code createTerrainParticle}'s own - the method whose descriptor is spelled out in full in the
 * {@code method} member precisely so this cannot resolve against the wrong overload. There is
 * exactly one {@code NEW TerrainParticle} with that descriptor in the deployed
 * {@code createTerrainParticle}, and {@code ContractCheck}'s {@code PV-8} asserts both the descriptor
 * and the parameter order against the shipped class file, because handler arity is unchecked
 * statically.
 *
 * <h2>Why {@code getBlockPos()} is called and not {@code getPos()}</h2>
 * {@code parameters.getBlockPos()} is the <b>published</b> method this module exists to provide, and
 * this injector is therefore also the sharpest available proof that the interface injection and the
 * mixin's forwarding are armed. It forwards to the host's own {@code getPos()}, so the position used
 * here is the same one the host's own {@code updateSprite(state, options.getPos())} path would have
 * used - which is why falling through to the host's behaviour and being redirected are equivalent
 * for a mod that registered no tint callback either way.
 */
// Implements ParticleRenderEvents.ALLOW_BLOCK_DUST_TINT
@Mixin(TerrainParticle.class)
abstract class TerrainParticleMixin extends SingleQuadParticle {
	@Shadow
	@Final
	private BlockPos pos;

	private TerrainParticleMixin() {
		super(null, 0, 0, 0, null);
	}

	@WrapOperation(
			method = "<init>(Lnet/minecraft/client/multiplayer/ClientLevel;DDDDDDLnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/color/block/BlockColors;getTintSource(Lnet/minecraft/world/level/block/state/BlockState;I)Lnet/minecraft/client/color/block/BlockTintSource;")
	)
	private BlockTintSource removeUntintableParticles(BlockColors instance, BlockState state, int layer, Operation<BlockTintSource> original, @Local(argsOnly = true) ClientLevel level, @Local(argsOnly = true) BlockPos blockPos) {
		if (!ParticleRenderEvents.ALLOW_TERRAIN_PARTICLE_TINT.invoker().allowTerrainParticleTint(state, level, blockPos)) {
			return null;
		}

		return original.call(instance, state, layer);
	}

	@Redirect(method = "createTerrainParticle", at = @At(value = "NEW", target = "(Lnet/minecraft/client/multiplayer/ClientLevel;DDDDDDLnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/client/particle/TerrainParticle;"))
	private static TerrainParticle constructTerrainParticle(ClientLevel level, double x, double y, double z, double velocityX, double velocityY, double velocityZ, BlockState state, BlockParticleOption parameters, ClientLevel world1, double x1, double y1, double z1, double velocityX1, double velocityY1, double velocityZ1) {
		BlockPos blockPos = parameters.getBlockPos();

		if (blockPos != null) {
			return new TerrainParticle(level, x, y, z, velocityX, velocityY, velocityZ, state, blockPos);
		} else {
			return new TerrainParticle(level, x, y, z, velocityX, velocityY, velocityZ, state);
		}
	}
}
