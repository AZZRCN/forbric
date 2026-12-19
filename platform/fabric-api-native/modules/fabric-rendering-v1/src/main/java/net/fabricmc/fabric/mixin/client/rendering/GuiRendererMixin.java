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

package net.fabricmc.fabric.mixin.client.rendering;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

import net.minecraft.client.gui.render.GuiRenderer;

/**
 * Forbric's adaptation of upstream's {@code GuiRendererMixin}.
 *
 * <p><b>Six of upstream's ten members are DELETED here</b>, and they are all one mechanism:
 * upstream's picture-in-picture renderer registry, which it hosts by shadowing
 * {@code GuiRenderer.pictureInPictureRenderers} and substituting a pooled renderer inside
 * {@code preparePictureInPictureState}. NeoForge 26.2 replaced that field, retyped the constructor's
 * third parameter and changed {@code preparePictureInPictureState}'s signature - measured with
 * {@code javap -p -c -l} on the deployed jar and quoted in full in
 * {@link net.fabricmc.fabric.impl.client.rendering.PictureInPictureBridge}'s javadoc. The shadowed
 * field no longer exists, so the mixin fails to apply at all:
 *
 * <pre>
 * InvalidMixinException: @Shadow field pictureInPictureRenderers was not located in the target class
 * net.minecraft.client.gui.render.GuiRenderer. No refMap loaded.
 * </pre>
 *
 * <p>The registry is ported, not dropped: {@code PictureInPictureBridge} re-hosts it on the host's
 * own {@code PictureInPictureRendererRegistration}/pool facility, reached from
 * {@code ClientHooksPictureInPictureMixin}. What is deleted here is upstream's second pool, which
 * would otherwise compete with the host's for the same renderer lifetime.
 *
 * <p>The two remaining members are kept because they resolve and are load-bearing:
 * {@code fixNonQuadIndexing} and {@code uploadPrimitivesIndividually} carry Fabric's non-quad GUI
 * pipeline support.
 */
@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {
	@WrapOperation(
			method = "executeDraw",
			at = @At(
					value = "INVOKE",
					target = "Lcom/mojang/blaze3d/systems/RenderPass;setIndexBuffer(Lcom/mojang/blaze3d/buffers/GpuBuffer;Lcom/mojang/blaze3d/IndexType;)V"
			)
	)
	private void fixNonQuadIndexing(RenderPass instance, GpuBuffer buffer, IndexType indexType, Operation<Void> original, @Coerce GuiRendererDrawAccessor draw) {
		RenderPipeline pipeline = draw.fabric$pipeline();

		if (pipeline.usePipelineDrawModeForGui() && pipeline.getPrimitiveTopology() != PrimitiveTopology.QUADS) {
			RenderSystem.AutoStorageIndexBuffer shapeIndexBuffer = RenderSystem.getSequentialBuffer(pipeline.getPrimitiveTopology());
			buffer = shapeIndexBuffer.getBuffer(((StagedVertexBufferDrawAccessor) draw.fabric$Draw()).fabric$indexCount());
			indexType = shapeIndexBuffer.type();
		}

		original.call(instance, buffer, indexType);
	}

	@ModifyExpressionValue(method = "addElementToMesh", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;scissorChanged(Lnet/minecraft/client/gui/navigation/ScreenRectangle;Lnet/minecraft/client/gui/navigation/ScreenRectangle;)Z"))
	private boolean uploadPrimitivesIndividually(boolean original, @Local RenderPipeline pipeline) {
		return original || pipeline.getPrimitiveTopology().connectedPrimitives;
	}
}
