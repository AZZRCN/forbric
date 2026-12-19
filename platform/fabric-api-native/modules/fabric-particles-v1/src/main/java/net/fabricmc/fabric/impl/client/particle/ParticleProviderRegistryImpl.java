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

package net.fabricmc.fabric.impl.client.particle;

import java.util.IdentityHashMap;
import java.util.Map;

import net.minecraft.client.particle.ParticleProvider;
import net.minecraft.client.particle.ParticleResources;
import net.minecraft.client.particle.SpriteSet;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;

import net.fabricmc.fabric.api.client.particle.v1.ParticleProviderRegistry;

/**
 * Upstream's registry, with its two writes retargeted onto the host's own public registration
 * methods.
 *
 * <h2>Why the retarget, and why it is not a weakening</h2>
 * Upstream's direct registry does
 * <pre>particleResources.providers.put(BuiltInRegistries.PARTICLE_TYPE.getId(type), provider);</pre>
 * - an <b>int</b> key into a field typed {@code Int2ObjectMap}. The deployed host has
 * <b>retyped</b> that field:
 * <pre>private final java.util.Map&lt;net.minecraft.resources.Identifier,
 *     net.minecraft.client.particle.ParticleProvider&lt;?&gt;&gt; providers;</pre>
 * measured with {@code javap -p -s} and visible in
 * {@code minecraft-patched-26.2.0.88-sources.jar:ParticleResources.java:47}. This is exactly the
 * shape the brief warns about for {@code @Accessor}: a member whose descriptor moved resolves zero
 * times, and the symptom is a launch failure or a silent miss rather than a compile error.
 *
 * <p>The host publishes the <i>same two registrations</i> as methods -
 * {@code register(ParticleType, ParticleProvider)} and
 * {@code register(ParticleType, SpriteParticleRegistration)} - and the second of them performs
 * exactly upstream's two writes (create a {@code MutableSpriteSet}, put it in {@code spriteSets},
 * put {@code provider.create(spriteSet)} in {@code providers}), keyed the host's way. So the module
 * calls those instead of poking the retyped field, and the classtweaker no longer has to widen
 * {@code providers} at all. The observable contract is unchanged: after
 * {@code register(type, provider)} the engine's own {@code makeParticle} finds the provider, because
 * {@code ParticleEngine.makeParticle} reads the very map these methods write.
 */
public final class ParticleProviderRegistryImpl implements ParticleProviderRegistry {
	public static final ParticleProviderRegistryImpl INSTANCE = new ParticleProviderRegistryImpl();

	static class DeferredParticleProviderRegistry implements ParticleProviderRegistry {
		private final Map<ParticleType<?>, ParticleProvider<?>> factories = new IdentityHashMap<>();
		private final Map<ParticleType<?>, PendingParticleProvider<?>> constructors = new IdentityHashMap<>();

		@Override
		public <T extends ParticleOptions> void register(ParticleType<T> type, ParticleProvider<T> provider) {
			factories.put(type, provider);
		}

		@Override
		public <T extends ParticleOptions> void register(ParticleType<T> type, PendingParticleProvider<T> factory) {
			constructors.put(type, factory);
		}

		@SuppressWarnings("unchecked")
		void applyTo(ParticleProviderRegistry registry) {
			for (Map.Entry<ParticleType<?>, ParticleProvider<?>> entry : factories.entrySet()) {
				ParticleType type = entry.getKey();
				ParticleProvider factory = entry.getValue();
				registry.register(type, factory);
			}

			for (Map.Entry<ParticleType<?>, PendingParticleProvider<?>> entry : constructors.entrySet()) {
				ParticleType type = entry.getKey();
				PendingParticleProvider constructor = entry.getValue();
				registry.register(type, constructor);
			}
		}
	}

	record DirectParticleProviderRegistry(ParticleResources particleResources) implements ParticleProviderRegistry {
		@Override
		public <T extends ParticleOptions> void register(ParticleType<T> type, ParticleProvider<T> provider) {
			particleResources.register(type, provider);
		}

		@Override
		public <T extends ParticleOptions> void register(ParticleType<T> type, PendingParticleProvider<T> constructor) {
			// An anonymous class rather than a lambda: ParticleResources.register is overloaded on two
			// functional interfaces (ParticleProvider and SpriteParticleRegistration), so a lambda has no
			// unambiguous target type. The cast inside is to the host's own sprite-set carrier, which the
			// classtweaker widens - and it is the identical object the host just put into spriteSets, so
			// FabricSpriteSet.getSprites() observes the list the host rebinds on a resource reload.
			particleResources.register(type, new ParticleResources.SpriteParticleRegistration<T>() {
				@Override
				public ParticleProvider<T> create(SpriteSet spriteSet) {
					return constructor.create(new FabricSpriteSetImpl((ParticleResources.MutableSpriteSet) spriteSet));
				}
			});
		}
	}

	ParticleProviderRegistry internalRegistry = new DeferredParticleProviderRegistry();

	private ParticleProviderRegistryImpl() { }

	@Override
	public <T extends ParticleOptions> void register(ParticleType<T> type, ParticleProvider<T> provider) {
		internalRegistry.register(type, provider);
	}

	@Override
	public <T extends ParticleOptions> void register(ParticleType<T> type, PendingParticleProvider<T> constructor) {
		internalRegistry.register(type, constructor);
	}

	public void initialize(ParticleResources particleResources) {
		ParticleProviderRegistry newRegistry = new DirectParticleProviderRegistry(particleResources);
		DeferredParticleProviderRegistry oldRegistry = (DeferredParticleProviderRegistry) internalRegistry;
		oldRegistry.applyTo(newRegistry);
		internalRegistry = newRegistry;
	}
}
