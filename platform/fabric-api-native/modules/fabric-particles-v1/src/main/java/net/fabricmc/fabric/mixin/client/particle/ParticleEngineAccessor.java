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

import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;

/**
 * Upstream's own text, verbatim. The selector is built by Mixin from <b>this accessor's own return
 * type</b> - {@code java.util.List} - and the deployed field is
 * {@code private static final List&lt;ParticleRenderType&gt; RENDER_ORDER} (measured with
 * {@code javap -p -s}), so the types agree. That agreement is the thing to re-measure before any
 * edit here: {@code MixinScope} checks accessors <b>by name only</b> and would not notice a retyped
 * field, and a retyped field makes the accessor resolve zero times and aborts the launch.
 */
@Mixin(ParticleEngine.class)
public interface ParticleEngineAccessor {
	@Accessor("RENDER_ORDER")
	static List<ParticleRenderType> getParticleRenderTypes() {
		throw new IllegalStateException();
	}
}
