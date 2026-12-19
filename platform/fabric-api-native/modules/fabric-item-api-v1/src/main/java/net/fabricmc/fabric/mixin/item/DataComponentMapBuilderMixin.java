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

package net.fabricmc.fabric.mixin.item;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;

import net.fabricmc.fabric.api.item.v1.FabricComponentMapBuilder;

/**
 * {@code DataComponentMap.Builder} as {@link FabricComponentMapBuilder} - and the one member of that
 * interface that had to be <b>chosen</b> rather than transcribed.
 *
 * <p>{@code get}, {@code getOrCreate}, {@code getOrEmpty} and {@code contains} are upstream's, verbatim.
 *
 * <p>{@code getOrDefault} is not. On Fabric, {@code DataComponentMap.Builder} implements only the
 * interfaces the module injects, so {@code FabricComponentMapBuilder.getOrDefault} is the only method
 * with that signature. On this host the class already inherits
 * {@code DataComponentGetter.getOrDefault(DataComponentType<? extends T>, T)} - a default with the
 * <b>same erasure</b> and the <b>same return value</b> but <b>different semantics</b>: Minecraft's
 * reads, Fabric's inserts. Two unrelated maximally-specific defaults on one class are an
 * {@code IncompatibleClassChangeError}, so exactly one has to be made concrete, and the choice is a
 * real one. Fabric's was taken, because it is the contract the member this module publishes
 * documents; the divergence and its exact observable consequence are named in
 * {@code ItemDivergences}.
 */
@Mixin(DataComponentMap.Builder.class)
abstract class DataComponentMapBuilderMixin implements FabricComponentMapBuilder {
	/**
	 * {@code get} is deliberately <b>not</b> declared here, and it is the one place where this module
	 * removes a method upstream has.
	 *
	 * <p>In vanilla, {@code DataComponentMap$Builder} has no {@code get} at all - so upstream's mixin
	 * adds one. NeoForge's patch adds it too
	 * ({@code public <T> T get(DataComponentType<? extends T>)}, {@code javap -p}), and Mixin refuses a
	 * mixin method that would overwrite a method the target already declares unless it is
	 * {@code @Overwrite}. Declaring it here would therefore mean overwriting a NeoForge-added method,
	 * which is the exact silent-discard shape of {@code JE26.2-lifecycle-interface-map.md} &sect;7.1.20.
	 *
	 * <p>Nothing is lost: {@code javap -p -c} shows the host's body is
	 * {@code (T) this.map.get(type)} - the same expression as Fabric's, character for character - and
	 * {@code ContractCheck} asserts that this jar's {@code FabricComponentMapBuilder.get} is satisfied
	 * by a concrete method on the injected target. So the member is published, implemented, and not
	 * overwritten.
	 */
	@Shadow
	@Final
	private Reference2ObjectMap<DataComponentType<?>, Object> map;

	@Shadow
	public abstract <T> DataComponentMap.Builder set(DataComponentType<T> dataComponentType, @Nullable T object);

	@Override
	@SuppressWarnings("unchecked")
	public <T> T getOrCreate(DataComponentType<T> type, Supplier<T> fallback) {
		if (!this.map.containsKey(type)) {
			T defaultValue = fallback.get();
			Objects.requireNonNull(defaultValue, "Cannot insert null values to component map builder");
			this.set(type, defaultValue);
		}

		return (T) this.map.get(type);
	}

	/**
	 * Fabric's {@code getOrDefault}, made concrete so that the class has one method for this erasure
	 * instead of two conflicting interface defaults. It is upstream's expression, unchanged:
	 * {@code getOrDefault} is documented as "gets the current value, or creates and adds a new value
	 * if it is not present", which is exactly {@code getOrCreate} with a constant fallback.
	 */
	@Override
	public <T> T getOrDefault(DataComponentType<T> type, T defaultValue) {
		Objects.requireNonNull(defaultValue, "Cannot insert null values to component map builder");
		return getOrCreate(type, () -> defaultValue);
	}

	@Override
	public <T> List<T> getOrEmpty(DataComponentType<List<T>> type) {
		// creating a new array list guarantees that the list in the map is mutable
		List<T> existing = new ArrayList<>(this.getOrCreate(type, Collections::emptyList));
		this.set(type, existing);
		return existing;
	}

	@Override
	public boolean contains(DataComponentType<?> type) {
		return this.map.containsKey(type);
	}
}
