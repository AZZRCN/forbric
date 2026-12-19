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

package net.fabricmc.fabric.mixin.registry.sync;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

import net.fabricmc.fabric.impl.registry.sync.RegistrySyncManager;
import net.fabricmc.fabric.impl.registry.sync.trackers.StateIdTracker;
import net.fabricmc.fabric.impl.registry.sync.trackers.vanilla.BlockItemTracker;

/**
 * Installs the vanilla-content trackers at the top of {@code Bootstrap.bootStrap()}, and defers the
 * registry freeze.
 *
 * <h2>The one injector that moved, and the measurement behind the substitute</h2>
 *
 * <p>Upstream anchors {@code afterInitialize} on
 * {@code @At(INVOKE, target = "Lnet/minecraft/server/Bootstrap;wrapStreams()V")}. <b>NeoForge deleted
 * that method outright</b>: {@code Bootstrap} has no {@code wrapStreams()} at all, and the deployed
 * {@code bootStrap()} names no such call — measured with {@code javap -p -c}, and reported by
 * MixinScope as {@code LOST} for the upstream jar.
 *
 * <p>The deployed body is, in order: the {@code isBootstrapped} guard, {@code Instant.now()},
 * {@code getstatic BuiltInRegistries.REGISTRY}, then the content bootstrap calls and finally
 * {@code BuiltInRegistries.bootStrap()}. Upstream's anchor sat at exactly that position — the first
 * call of the method body, after the guard — so the substitute is
 * {@code @At(INVOKE, target = "Ljava/time/Instant;now()Ljava/time/Instant;", ordinal = 0,
 * shift = BEFORE)}: the first instruction of the body proper.
 *
 * <p><b>Why not {@code @At("HEAD")}.</b> Head is <em>before</em> the {@code isBootstrapped} guard, and
 * {@code bootStrap()} is guarded precisely because it can run more than once; on a second call
 * {@code StateIdTracker.register} would throw {@code IllegalStateException("Trying to register a
 * tracker for registry ... more than once!")}. The guard is not decoration — {@code MainMixin} and
 * the client's {@code MinecraftMixin} both call {@code BuiltInRegistries.bootStrap()} later in the
 * launch.
 *
 * <p><b>Why not the {@code BuiltInRegistries.bootStrap()} call site</b>, which the second injector
 * below already names. By that point {@code FireBlock.bootStrap()},
 * {@code ComposterBlock.bootStrap()}, {@code EntityType}, {@code DispenseItemBehavior.bootStrap()} and
 * {@code CauldronInteractions.bootStrap()} have already run, so the block registry is already
 * partially populated and registering the state-id tracker there would change the order in which
 * vanilla's own block states are assigned. That is a silent wrong answer, not a retarget.
 */
@Mixin(Bootstrap.class)
public class BootstrapMixin {
	// NeoForge removed Bootstrap.wrapStreams(); the first instruction of the body after the
	// isBootstrapped guard is where upstream's anchor used to be. See this class's javadoc.
	@Inject(method = "bootStrap", at = @At(value = "INVOKE", target = "Ljava/time/Instant;now()Ljava/time/Instant;", ordinal = 0, shift = At.Shift.BEFORE))
	private static void afterInitialize(CallbackInfo info) {
		// These seemingly pointless accesses are done to make sure each
		// static initializer is called, to register vanilla-provided blocks
		// and items from the respective classes - otherwise, they would
		// duplicate our calls from below.
		Object oBlock = Blocks.AIR;
		Object oFluid = Fluids.EMPTY;
		Object oItem = Items.AIR;

		// state ID tracking
		StateIdTracker.register(BuiltInRegistries.BLOCK, Block.BLOCK_STATE_REGISTRY, (block) -> block.getStateDefinition().getPossibleStates());
		StateIdTracker.register(BuiltInRegistries.FLUID, Fluid.FLUID_STATE_REGISTRY, (fluid) -> fluid.getStateDefinition().getPossibleStates());

		// map tracking
		BlockItemTracker.register(BuiltInRegistries.ITEM);

		RegistrySyncManager.bootstrapRegistries();
	}

	@Redirect(method = "bootStrap", at = @At(value = "INVOKE", target = "Lnet/minecraft/core/registries/BuiltInRegistries;bootStrap()V"))
	private static void delayRegistryFreeze() {
		BuiltInRegistries.createContents();
	}
}
