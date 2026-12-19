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

package net.fabricmc.fabric.mixin.registry.sync.client;

import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.client.particle.ParticleResources;

/**
 * Keeps this module's client mixin list IDENTICAL to upstream's, while doing nothing - because the
 * mechanism upstream used here does not exist on this host, and Mixin refuses to pretend otherwise.
 *
 * <h2>What upstream does, and what the deployed class is</h2>
 *
 * <p>Upstream declares
 *
 * <pre>
 *   &#64;Final &#64;Shadow private Int2ObjectMap&lt;ParticleProvider&lt;?&gt;&gt; providers;
 *
 *   &#64;Inject(method = "&lt;init&gt;", at = &#64;At("RETURN"))
 *   public void onInit(CallbackInfo info) {
 *       Int2ObjectMapTracker.register(BuiltInRegistries.PARTICLE_TYPE, "ParticleEngine.providers", providers);
 *   }
 * </pre>
 *
 * <p>The deployed class, {@code javap -p} of {@code minecraft-patched-26.2.0.88.jar}:
 *
 * <pre>
 *   private final java.util.Map&lt;net.minecraft.resources.Identifier,
 *                            net.minecraft.client.particle.ParticleProvider&lt;?&gt;&gt; providers;
 * </pre>
 *
 * <p>The field still exists and is still called {@code providers}, but its type is
 * {@code Map&lt;Identifier, ParticleProvider&lt;?&gt;&gt;} and not
 * {@code it.unimi.dsi.fastutil.ints.Int2ObjectMap&lt;ParticleProvider&lt;?&gt;&gt;}. A
 * {@code @Shadow} matches on name AND descriptor, so Mixin fails the launch:
 *
 * <pre>
 *   InvalidMixinException: &#64;Shadow field providers was not located in the target class
 *   net.minecraft.client.particle.ParticleResources. No refMap loaded.
 *     at MixinPreProcessorStandard.attachFields(MixinPreProcessorStandard.java:638)
 * </pre>
 *
 * <h2>The verdict: OBSOLETED, and why it is not merely a type error to work around</h2>
 *
 * <p>{@code Int2ObjectMapTracker} exists to keep a map keyed by <b>raw integer id</b> in step with the
 * registry when {@code RemappableRegistry.remap} renumbers it: {@code onRemap} rebuilds the map through
 * {@code RemapState.getRawIdChangeMap()}, and {@code onEntryAdded} restores mappings that were culled.
 * A map keyed by {@code Identifier} has nothing to rebuild - a remap reorders raw ids and leaves
 * identifiers exactly where they were - so on this host there is no state to track and the correct
 * action is none.
 *
 * <p>Working around it would mean inventing a tracker for a key space that cannot change, or building
 * an {@code Int2ObjectMap} view over an {@code Identifier}-keyed map and keeping the two in step; both
 * would be new behaviour with no upstream meaning. The class is therefore kept - so that this module's
 * client mixin list remains upstream's four, name for name, and a reviewer can see that nothing was
 * silently dropped - and it applies as a no-op.
 *
 * <p>{@code ContractCheck}'s RS16 re-measures the premise from the deployed jar on every build: if a
 * future host restores an {@code Int2ObjectMap} field called {@code providers}, the check fails and
 * says this verdict is obsolete and that the tracker must be restored.
 */
@Mixin(ParticleResources.class)
public class ParticleResourcesMixin {
}
