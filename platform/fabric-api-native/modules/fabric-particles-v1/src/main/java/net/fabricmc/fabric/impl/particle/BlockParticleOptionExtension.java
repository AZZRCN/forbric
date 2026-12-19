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

/**
 * Upstream's internal setter for a {@link net.minecraft.core.particles.BlockParticleOption}'s block
 * position.
 *
 * <p><b>This member is reproduced, and it mutates.</b> Upstream's contract is "mutate the position
 * on this option", and that is what the implementation does: it writes the host's own
 * {@code net.minecraft.core.particles.BlockParticleOption.pos} field in place, through this
 * module's {@code BlockParticleOptionMixin}.
 *
 * <p>This used to be refused here on the claim that the host's
 * {@code private final net.minecraft.core.BlockPos pos} had "no forwarding target". That claim was
 * false on this platform: the module's class tweaker carries
 * {@code mutable field net/minecraft/core/particles/BlockParticleOption pos
 * Lnet/minecraft/core/BlockPos;}, the same directive family the biome module already uses, and the
 * runtime translates it into an access-transformer line that clears {@code ACC_FINAL}. The field is
 * therefore writable, and the write keeps the option the <i>same object</i> - which is the part of
 * upstream's contract a rebuild through the three-argument constructor cannot preserve, because a
 * rebuilt option is a different instance and any reference the caller kept would still describe the
 * old position.
 *
 * <p>This is an IMPL type, not published API; nothing in the published surface is affected by it.
 * The five game sites that upstream patches (Breeze, BrushItem, ParticleUtils, ServerPlayer,
 * Warden) call it exactly as upstream does and return the very option the game constructed.
 */
public interface BlockParticleOptionExtension {
	/**
	 * Mutates this option's block position, in place.
	 *
	 * <p>The write targets the host's own field, so {@code getPos()} and every other reader of the
	 * option observe the new position immediately, and this object stays the same object.
	 *
	 * @param pos the new position, or {@code null} when it is not applicable
	 */
	void fabric_setBlockPos(@Nullable BlockPos pos);
}
