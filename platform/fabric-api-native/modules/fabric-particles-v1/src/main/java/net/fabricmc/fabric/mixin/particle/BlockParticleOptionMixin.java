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

package net.fabricmc.fabric.mixin.particle;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;

import net.fabricmc.fabric.api.particle.v1.FabricBlockParticleOption;
import net.fabricmc.fabric.impl.particle.BlockParticleOptionExtension;

/**
 * The bridge that makes {@link FabricBlockParticleOption} and
 * {@link BlockParticleOptionExtension} real on a {@link BlockParticleOption}.
 *
 * <h2>One position, and it is the host's</h2>
 * The deployed host already declares {@code private BlockPos pos} and answers {@code getPos()} from
 * it. This mixin stores no {@code @Unique} field of its own: {@link #getBlockPos()} forwards to the
 * host's getter and {@link #fabric_setBlockPos} writes the host's own field through the
 * {@link #pos} shadow. A second, Fabric-owned position would be a <i>different</i> value from the
 * one the host serialises and the one {@code TerrainParticle.createTerrainParticle} reads. One
 * position, one owner. This is also why the module declares ZERO {@code @Unique} fields - the
 * documented {@code @Unique} instance-field-initialiser defect is designed out rather than
 * repaired.
 *
 * <h2>Why this is a field write and not a rebuild</h2>
 * Upstream's contract for {@code fabric_setBlockPos} is "mutate the position on this option", and
 * object identity is part of that contract: a caller that kept the reference it passed around must
 * see the new position on the same object. Rebuilding through
 * {@code new BlockParticleOption(type, state, pos)} would produce an equal-looking option with a
 * different identity and would leave the original reference describing the old position. So the
 * host's field is written in place here. The write must not target a final field: the module's
 * class tweaker clears {@code ACC_FINAL} on it
 * ({@code mutable field .../BlockParticleOption pos Lnet/minecraft/core/BlockPos;}), which the
 * runtime turns into an access-transformer line, and the {@code @Mutable} on the shadow declares
 * the same thing to Mixin. With both, the merged write is legal at run time.
 *
 * <h2>No {@code streamCodec} injector</h2>
 * The host's own {@code BlockParticleOption.streamCodec} already writes the position optionally,
 * through {@code NeoForgeStreamCodecs.connectionAware(...)} - the same "sync it only when the peer
 * can decode it, otherwise emit exactly the vanilla bytes" rule upstream's
 * {@code ExtendedBlockParticleOptionStreamCodec} implements. That is OBSOLETED, and
 * {@code ContractCheck}'s {@code PV-5} re-measures the call site so a host that dropped it fails the
 * build and says the obsoletion is over.
 *
 * <p>Only two methods are declared, both required by an interface the class tweaker injects, and
 * neither is an injector: {@link #getBlockPos()} answers, and {@link #fabric_setBlockPos} mutates.
 */
@Mixin(BlockParticleOption.class)
abstract class BlockParticleOptionMixin implements FabricBlockParticleOption, BlockParticleOptionExtension {
	/**
	 * The host's own position field, made writable by the class tweaker's
	 * {@code mutable field .../BlockParticleOption pos} directive. {@code @Mutable} tells Mixin the
	 * same thing: this shadow is assigned, and the target's {@code ACC_FINAL} is cleared so the
	 * merged write is legal at run time.
	 */
	@Shadow
	@Final
	@Mutable
	private BlockPos pos;

	@Override
	@Nullable
	public BlockPos getBlockPos() {
		// The host's own field. Deliberately not a copy: FabricBlockParticleOption.create, the
		// host's streamCodec and TerrainParticle all have to be looking at the same BlockPos, or
		// the position a particle is tinted with is not the position it was serialised with.
		return ((BlockParticleOption) (Object) this).getPos();
	}

	@Override
	public void fabric_setBlockPos(@Nullable BlockPos pos) {
		// In-place mutation of the host's field. Not a rebuild: the identity of this option is part
		// of upstream's contract, and a rebuilt option would be a different object while the
		// reference the caller already holds would still carry the old position.
		this.pos = pos;
	}
}
