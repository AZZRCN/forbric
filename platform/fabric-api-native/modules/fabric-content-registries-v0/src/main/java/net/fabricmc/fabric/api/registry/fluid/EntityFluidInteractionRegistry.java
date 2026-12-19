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

package net.fabricmc.fabric.api.registry.fluid;

import java.util.Collection;
import java.util.Collections;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityFluidInteraction;
import net.minecraft.world.level.material.Fluid;

import net.fabricmc.fabric.impl.content.registry.fluid.EntityFluidInteractionRegistryImpl;

/**
 * A registry for fluid tags, that should be tracked by {@link Entity}'s {@link EntityFluidInteraction}.
 *
 * <h2>Refused on this host, with the measurement (2026-10-24)</h2>
 * Upstream implements this family with seven mixins that hook <b>vanilla's water checks</b>: the
 * {@code Entity.isUnderWater()} call inside {@code updateSwimming}, the {@code FluidState.is(TagKey)}
 * test inside {@code isInWater}/{@code isEyeInFluid}, and the accessors that keep a per-entity set of
 * touched custom fluids. Measured with {@code javap -p -c} of the deployed
 * {@code net.minecraft.world.entity.Entity}, <b>neither call exists in {@code updateSwimming} any more</b>:
 * NeoForge replaced them with its fluid-interaction abstraction -
 * {@code EntityFluidInteraction.isInFluidMatching(Entity, InFluidPredicate)} over a per-entity
 * {@code EntityFluidInteraction} built in the constructor. The two models are not the same shape:
 * NeoForge's per-fluid behaviour lives on {@code FluidType.canSwim(Entity)} and friends, which is
 * <b>per fluid type</b>, while upstream's {@link FluidBehavior} is <b>per (entity, fluid tag)</b> pair.
 * There is no seam where the latter can be expressed on the former without rewriting what a mod's
 * behaviour means, and a rewrite nobody can validate is exactly what this project refuses to ship.
 *
 * <p>So the seven mixins are not applied, and this API refuses where a mod would <b>write</b> state,
 * while its readers answer truthfully: nothing is registered, so
 * {@link #getFluidBehavior} answers {@code null} and {@link #getCustomInteractableFluids} answers an
 * empty collection. A mod that registers gets an exception naming this reason at its own init instead of
 * a silent no-op; a mod that only queries sees the truth.
 */
public final class EntityFluidInteractionRegistry {
	/**
	 * Why {@link #register} refuses. Kept in one place so the message a mod sees and the note in the
	 * module manifest cannot drift apart.
	 */
	public static final String REFUSAL_REASON =
			"EntityFluidInteractionRegistry is refused on this host: upstream implements it by hooking"
					+ " vanilla's Entity.isUnderWater() and FluidState.is(TagKey) calls inside updateSwimming, and"
					+ " the deployed Minecraft no longer makes either call - NeoForge rebuilt that path around"
					+ " EntityFluidInteraction.isInFluidMatching(Entity, InFluidPredicate) and expresses per-fluid"
					+ " behaviour on FluidType.canSwim(Entity), which is per fluid type rather than per"
					+ " (entity, fluid tag). Registering here would store a behaviour that no game code consults.";

	private EntityFluidInteractionRegistry() {
	}

	/**
	 * Registers a tracked fluid tag.
	 *
	 * @param fluid tag representing a fluid type that should be tracked.
	 * @param behavior an instance defining the behavior of the fluid
	 * @throws UnsupportedOperationException always, naming {@link #REFUSAL_REASON}
	 */
	public static void register(TagKey<Fluid> fluid, FluidBehavior behavior) {
		Objects.requireNonNull(fluid, "fluid can't be null!");
		Objects.requireNonNull(behavior, "behavior can't be null!");

		throw new UnsupportedOperationException(REFUSAL_REASON);
	}

	/**
	 * Returns the custom registered fluid behavior.
	 *
	 * <p>Always {@code null} here: {@link #register} cannot succeed, so nothing is ever tracked. Answering
	 * the truth is better than answering a constant that pretends otherwise.
	 *
	 * @param fluid  tag representing a fluid type
	 * @return {@code null}, always
	 */
	@Nullable
	public static FluidBehavior getFluidBehavior(TagKey<Fluid> fluid) {
		Objects.requireNonNull(fluid, "fluid can't be null!");

		return null;
	}

	/**
	 * Returns a collection of registered fluid tags with custom behavior.
	 *
	 * @return an empty collection, always - see the class comment
	 */
	public static Collection<TagKey<Fluid>> getCustomInteractableFluids() {
		return Collections.emptyList();
	}
}
