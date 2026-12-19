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

package net.fabricmc.fabric.mixin.resource;

import java.util.Set;
import java.util.function.Predicate;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.repository.Pack;

import net.fabricmc.fabric.api.resource.v1.FabricResource;
import net.fabricmc.fabric.impl.resource.PackSourceTracker;
import net.fabricmc.fabric.impl.resource.pack.FabricPack;

/**
 * Implements pack source tracking (for {@link FabricResource}).
 * {@link PackResources} doesn't hold a reference to its {@link net.minecraft.server.packs.repository.PackSource}
 * so we store the source in a global tracker when the resource packs are created.
 *
 * @see PackSourceTracker
 */
@Mixin(Pack.class)
abstract class PackMixin implements FabricPack {
	/**
	 * {@code null} means "no custom predicate has been installed", i.e. every parent is enabled.
	 *
	 * <h2>Why this field has no initialiser, and why that is a design decision</h2>
	 *
	 * <p>Upstream declares this as
	 * {@code @Unique private Predicate<Set<String>> parentsPredicate = DEFAULT_PARENT_PREDICATE},
	 * with a sibling {@code @Unique private static final Predicate<Set<String>> DEFAULT_PARENT_PREDICATE}.
	 * <b>This module deliberately does not.</b> On this host a {@code @Unique} INSTANCE field
	 * initialiser of a mixin is SILENTLY DROPPED when the target is a Minecraft class on the
	 * transform path: the field is merged into the target, the initialiser is never written, the
	 * field stays {@code null}, and the log stays clean
	 * ({@code probe/evidence/UNIQUE-FIELD-INITIALISER-DETECTION-2026-10-06.md}). {@code Pack} is the
	 * measured instance of that defect, and this very field is the one that produced
	 * <pre>
	 *   NullPointerException: Cannot invoke "Predicate.test(Object)" because "this.parentsPredicate" is null
	 *     at net.minecraft.server.packs.repository.Pack.fabric$parentsEnabled(Pack.java:566)
	 *     &lt;- net.fabricmc.fabric.impl.resource.pack.ModPackResourcesUtil.refreshAutoEnabledPacks
	 *     &lt;- PackRepositoryMixin.handleAutoEnableDisable
	 *     &lt;- Minecraft.&lt;init&gt;(Minecraft.java:563)
	 * </pre>
	 * out of client startup - the blocker between Sodium and terrain.
	 *
	 * <p>The initial value is therefore expressed as {@code null} and read back as "no custom
	 * predicate", which is exactly the state upstream's sentinel represents. The static sentinel was
	 * removed with it rather than kept: a static initialiser is a DIFFERENT mechanism, this
	 * workstream did not measure it, and the module does not need to depend on it. The module
	 * consequently carries no field initialiser of any kind on a mixin.
	 *
	 * <p>The two are observably identical: upstream's test is
	 * {@code parentsPredicate != DEFAULT_PARENT_PREDICATE}, and {@code DEFAULT_PARENT_PREDICATE} is a
	 * PRIVATE constant of the mixin that no other class can name, so the only reachable states are
	 * "never assigned" (hidden false, parents enabled true) and "assigned some caller-supplied
	 * predicate" (hidden true, parents enabled = that predicate's answer).
	 */
	@Unique
	private Predicate<Set<String>> parentsPredicate;

	@Shadow
	public abstract PackLocationInfo location();

	@Inject(method = "open", at = @At("RETURN"))
	private void onCreateResourcePack(CallbackInfoReturnable<PackResources> cir) {
		PackSourceTracker.setSource(cir.getReturnValue(), location().source());
	}

	@Override
	public boolean fabric$isHidden() {
		return this.parentsPredicate != null;
	}

	@Override
	public boolean fabric$parentsEnabled(Set<String> enabled) {
		Predicate<Set<String>> predicate = this.parentsPredicate;
		return predicate == null || predicate.test(enabled);
	}

	@Override
	public void fabric$setParentsPredicate(Predicate<Set<String>> predicate) {
		this.parentsPredicate = predicate;
	}
}
