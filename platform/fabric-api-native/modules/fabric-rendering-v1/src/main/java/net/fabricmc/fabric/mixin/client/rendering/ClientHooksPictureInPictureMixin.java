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

import java.util.List;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.client.gui.PictureInPictureRendererRegistration;

import net.fabricmc.fabric.impl.client.rendering.PictureInPictureBridge;

/**
 * The one host moment at which the picture-in-picture renderer list exists.
 *
 * <p>{@code GameRenderer}'s constructor builds that list and hands it to
 * {@code ClientHooks.gatherPictureInPictureRenderers}, which copies it, posts NeoForge's
 * {@code RegisterPictureInPictureRenderersEvent} on FML's MOD event bus and returns
 * {@code List.copyOf(...)}. Forbric has no mod-event-bus facility, so this module cannot be a
 * listener of that event - but it does not need to be: it appends its registrations to the value the
 * host is about to hand to the {@code GuiRenderer} constructor, which is the same list, one moment
 * later. Nothing about the host's own registrations changes; the method is only modified when a mod
 * actually registered a Fabric picture-in-picture renderer.
 */
@Mixin(ClientHooks.class)
abstract class ClientHooksPictureInPictureMixin {
	@ModifyReturnValue(method = "gatherPictureInPictureRenderers", at = @At("RETURN"))
	private static List<PictureInPictureRendererRegistration<?>> fabric$addRenderers(
			List<PictureInPictureRendererRegistration<?>> original) {
		return PictureInPictureBridge.install(original);
	}
}
