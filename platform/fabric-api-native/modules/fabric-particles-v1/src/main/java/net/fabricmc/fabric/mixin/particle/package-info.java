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

/**
 * The seven block-position mixins upstream ships in this package, of which this module ships five.
 *
 * <p>{@code EntityMixin} and {@code LivingEntityMixin} are <b>absent, and they are absent because
 * they are OBSOLETED</b>: the deployed NeoForge 26.2 patch already constructs those two options
 * through the position-carrying constructor. Measured with {@code javap -p -c}: at
 * {@code Entity.spawnSprintParticle} the call is
 * {@code new BlockParticleOption(ParticleTypes.BLOCK, blockState, pos)} with
 * {@code pos = this.getOnPosLegacy()} - the same expression upstream's handler computed - and at
 * {@code LivingEntity.checkFallDamage} it is
 * {@code new BlockParticleOption(ParticleTypes.BLOCK, onState, pos)} with the {@code pos} parameter
 * upstream's handler passed. Their {@code @At} targets therefore resolve <b>zero times</b>
 * ({@code MixinScope} reports both {@code LOST fatal=yes}); under this module's
 * {@code required: true} + {@code injectors.defaultRequire = 1} leaving them in would be a launch
 * failure rather than a divergence. {@code ContractCheck}'s {@code PV-4} re-measures both call sites,
 * so if a future host ever goes back to the two-argument constructor the build fails and says the
 * obsoletion has expired.
 */
package net.fabricmc.fabric.mixin.particle;
