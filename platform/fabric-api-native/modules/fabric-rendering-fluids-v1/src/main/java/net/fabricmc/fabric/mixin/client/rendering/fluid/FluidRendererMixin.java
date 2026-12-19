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

package net.fabricmc.fabric.mixin.client.rendering.fluid;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.BlockAndLightGetter;
import net.minecraft.world.level.material.FluidState;

import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderingRegistry;
import net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingImpl;
import net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingRegistryImpl;

@Mixin(FluidRenderer.class)
public class FluidRendererMixin {
	@Inject(method = "tesselate", at = @At("HEAD"), cancellable = true)
	public void onHeadRender(BlockAndTintGetter view, BlockPos pos, FluidRenderer.Output output, BlockState blockState, FluidState fluidState, CallbackInfo ci) {
		if (FluidRenderingImpl.IS_RENDERING_VANILLA_DEFAULT.isBound()) {
			// Don't attempt to get a handler when we're already rendering the vanilla default, otherwise we'll end up in an infinite loop
			return;
		}

		FluidRenderHandler handler = FluidRenderingRegistry.get(fluidState.getType());

		if (handler != null) {
			handler.renderFluid((FluidRenderer) (Object) this, pos, view, output, blockState, fluidState);
			ci.cancel();
		}
	}

	/**
	 * The overlay decision, re-hosted on the deployed host's own call site.
	 *
	 * <p><b>What upstream does, and why it does not survive.</b> Upstream's second injector into
	 * {@code tesselate} is {@code @ModifyExpressionValue} over
	 * {@code @Expression("? instanceof HalfTransparentBlock")} with a
	 * {@code @Local(name = "relativeBlock")}. It replaces Fabric's only non-registry clause -
	 * {@code relativeBlock instanceof HalfTransparentBlock || relativeBlock instanceof LeavesBlock} -
	 * with {@link FluidRenderingRegistry#isBlockTransparent}.
	 *
	 * <p>NeoForge 26.2 <b>deleted both the local and the {@code instanceof}</b>. Measured with
	 * {@code javap -p -c} on the deployed {@code minecraft-patched-26.2.0.88.jar}: the token
	 * {@code instanceof} occurs <b>zero</b> times in the whole of {@code FluidRenderer}, and
	 * {@code FluidRenderer.java.patch} shows the replacement verbatim -
	 * {@code Block relativeBlock = faceState.getBlock(); if (relativeBlock instanceof ...)} became
	 * {@code if (faceState.shouldDisplayFluidOverlay(level, pos.relative(faceDir), fluidState))}.
	 * An expression injector that matches nothing is fatal under this config's
	 * {@code injectors.defaultRequire = 1}, so the upstream form cannot be kept.
	 *
	 * <p><b>Why this is a reproduction and not an approximation.</b> The host's replacement is a
	 * <i>single</i> call site - one {@code invokevirtual}, the only occurrence of
	 * {@code BlockState.shouldDisplayFluidOverlay} in the whole patched Minecraft jar - and its
	 * behaviour on the default path is the <b>same clause</b> Fabric used: measured with
	 * {@code javap -p -c}, {@code IBlockStateExtension.shouldDisplayFluidOverlay} forwards to
	 * {@code Block.shouldDisplayFluidOverlay}, whose NeoForge default body is
	 * {@code getBlock() instanceof HalfTransparentBlock || getBlock() instanceof LeavesBlock} -
	 * clause for clause {@link FluidRenderingRegistryImpl}'s own default. The injection point moved;
	 * the question and the answer did not.
	 *
	 * <p>The wrap therefore has exactly upstream's reach: a registered transparency wins (Fabric's
	 * answer, unchanged), and where nothing is registered the host's own answer is used - which on
	 * the default path IS Fabric's answer. The one case where the two can differ is a NeoForge block
	 * that overrides {@code shouldDisplayFluidOverlay} for itself; that facility has no Fabric
	 * analogue, it is recorded as a runtime divergence by name, and taking the host's answer there is
	 * the conservative direction (such a block keeps the picture the host gave it).
	 *
	 * <p><b>The descriptor below is copied from bytecode, and the first version of it was wrong.</b>
	 * The second parameter is {@code net.minecraft.world.level.BlockAndLightGetter} - neither the
	 * {@code net.minecraft.world.level.BlockAndTintGetter} nor the
	 * {@code net.minecraft.client.renderer.block.BlockAndTintGetter} that the {@code tesselate}
	 * signature one frame up suggests. It was written from a wrapped terminal line rather than from
	 * {@code javap -p -s}, and {@code MixinScope --side client} reported this injector as resolving
	 * 0 times against the patched jar, which is what caught it. The {@code at} target and the
	 * handler's parameter list must agree with the invoke descriptor exactly; both are now taken
	 * from it, and the guard re-checks the same descriptor by reflection at launch.
	 */
	@WrapOperation(method = "tesselate", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/world/level/block/state/BlockState;shouldDisplayFluidOverlay(Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/material/FluidState;)Z"))
	private boolean modifyNonOverlayCheck(BlockState faceState, BlockAndLightGetter level, BlockPos pos, FluidState fluidState, Operation<Boolean> original) {
		if (FluidRenderingRegistryImpl.hasTransparencyOverride(faceState.getBlock())) {
			return FluidRenderingRegistryImpl.isBlockTransparent(faceState.getBlock());
		}

		return original.call(faceState, level, pos, fluidState);
	}
}
