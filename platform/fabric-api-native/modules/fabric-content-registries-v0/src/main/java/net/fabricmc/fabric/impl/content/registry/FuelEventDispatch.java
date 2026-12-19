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

package net.fabricmc.fabric.impl.content.registry;

import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.core.HolderLookup;
import net.minecraft.world.flag.FeatureFlagSet;

import net.fabricmc.fabric.api.registry.FuelValueEvents;

/**
 * Carries the {@link FuelValueEvents.Context} from the host frame that has the
 * {@link HolderLookup.Provider} to the frame that has the builder.
 *
 * <h2>Why a hand-off exists at all</h2>
 *
 * <p>On the deployed host the builder population and the vanilla exclusion moved into
 * {@code FuelValues.vanillaBurnTimes(FuelValues.Builder, int)}, while the
 * {@link HolderLookup.Provider} and {@link FeatureFlagSet} stayed in the three-argument
 * {@code vanillaBurnTimes(HolderLookup.Provider, FeatureFlagSet, int)}. The two-argument
 * method holds only a {@code HolderLookup<Item>}, which cannot be widened back into a
 * provider, so the context cannot be rebuilt there.
 *
 * <p>The three-argument method creates the builder and immediately calls the two-argument
 * one on the same thread, so the mixin wraps that call, publishes the context here for the
 * duration of the call, and clears it in a {@code finally}. A direct call to the
 * two-argument method (no provider-carrying frame) leaves this unset; the mixin then leaves
 * vanilla behaviour untouched and names the divergence once, instead of handing a listener a
 * context whose lookups would throw.
 *
 * <p>The dispatch point is printed once, naming the real host instruction the events fire
 * around ({@code Builder.remove(TagKey)} inside the two-argument method), so "ran" is
 * distinguishable from "never ran" in a pack log.
 */
public final class FuelEventDispatch {

	/** Printed once per process, naming the real dispatch point. */
	public static final String DISPATCH = "FORBRIC-FUEL-EVENTS-DISPATCH";

	/** Printed once per process if the builder frame is reached without a provider frame. */
	public static final String MISSING_HANDOFF = "FORBRIC-FUEL-EVENTS-DIVERGENCE";

	private static final ThreadLocal<FuelValueEvents.Context> CONTEXT = new ThreadLocal<>();
	private static final AtomicBoolean DISPATCH_REPORTED = new AtomicBoolean();
	private static final AtomicBoolean MISSING_REPORTED = new AtomicBoolean();

	private FuelEventDispatch() {
	}

	public static void enter(HolderLookup.Provider registries, FeatureFlagSet enabledFeatures, int baseSmeltTime) {
		CONTEXT.set(new FuelRegistryEventsContextImpl(registries, enabledFeatures, baseSmeltTime));
	}

	public static void exit() {
		CONTEXT.remove();
	}

	public static FuelValueEvents.Context current() {
		return CONTEXT.get();
	}

	public static void reportDispatch() {
		if (DISPATCH_REPORTED.compareAndSet(false, true)) {
			System.out.println("[Forbric] " + DISPATCH
					+ " method=vanillaBurnTimes(FuelValues$Builder,int)"
					+ " build=after vanilla adds before=Builder.remove(TagKey)"
					+ " exclusions=after Builder.remove(TagKey)"
					+ " context=registries+enabledFeatures+baseSmeltTime"
					+ " provider=hand-off-from vanillaBurnTimes(Provider,FeatureFlagSet,int)"
					+ " reason=the host moved the builder population and the vanilla exclusion out of"
					+ " the provider-carrying three-argument method, so the events fire where the host"
					+ " actually populates the builder");
		}
	}

	public static void reportMissingHandoff() {
		if (MISSING_REPORTED.compareAndSet(false, true)) {
			System.out.println("[Forbric] " + MISSING_HANDOFF
					+ " method=vanillaBurnTimes(FuelValues$Builder,int)"
					+ " provider=absent"
					+ " action=no-dispatch(left vanilla builder untouched)"
					+ " reason=FuelValueEvents.Context.registries() promises a HolderLookup.Provider,"
					+ " and only the three-argument vanillaBurnTimes(Provider,FeatureFlagSet,int) has"
					+ " one; this call did not come through it, so no listener is given a context whose"
					+ " lookups would throw");
		}
	}
}
