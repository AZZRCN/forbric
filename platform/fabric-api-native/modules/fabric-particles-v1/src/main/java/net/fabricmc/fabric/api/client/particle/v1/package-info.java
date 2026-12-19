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
 * The client half of Fabric's particle API: {@link
 * net.fabricmc.fabric.api.client.particle.v1.ParticleProviderRegistry} for registering providers,
 * {@link net.fabricmc.fabric.api.client.particle.v1.ParticleGroupRegistry} for registering render
 * groups and their order, {@link net.fabricmc.fabric.api.client.particle.v1.FabricSpriteSet} for the
 * sprite set handed to a pending provider, and {@link
 * net.fabricmc.fabric.api.client.particle.v1.ParticleRenderEvents} for terrain-particle tinting.
 *
 * <p>These types are in the module's common class path but are client-only in fact: every one of
 * them names a {@code net.minecraft.client.*} type, and the module's client mixin config is gated by
 * Mixin's own {@code client} key. Nothing loads them on a dedicated server.
 */
package net.fabricmc.fabric.api.client.particle.v1;
