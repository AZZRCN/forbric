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

package net.fabricmc.fabric.mixin.screen;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;

import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.neoforged.neoforge.client.ClientHooks;

/**
 * Upstream's {@code GuiMixin.onExtractGui}, retargeted one class over because the call it names was
 * <b>re-homed by the host patch</b>. This is the ONLY injector in this module that is not upstream's
 * selector verbatim, and every claim below is a measurement of the deployed patched jar
 * ({@code minecraft-patched-26.2.0.88.jar}, {@code javap -p -c}).
 *
 * <h2>Why the move is forced rather than chosen</h2>
 *
 * <p>Upstream's selector is
 * {@code @At(INVOKE, target = "Lnet/minecraft/client/gui/screens/Screen;extractRenderStateWithTooltipAndSubtitles(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V")}
 * inside {@code Gui.extractRenderState}. Measured:
 *
 * <ul>
 *   <li>{@code Gui.extractRenderState(DeltaTracker, boolean, boolean)} contains <b>zero</b> calls to
 *       that descriptor. The screen branch is
 *       {@code invokestatic ClientHooks.extractScreen(Screen, Stack, GuiGraphicsExtractor, IIF)V} at
 *       offset 250.</li>
 *   <li>the same callee with the same descriptor exists <b>exactly once</b> in the deployed game, at
 *       offset 36 of {@code ClientHooks.extractScreenInternal(Screen, GuiGraphicsExtractor, IIF)V},
 *       which is {@code private static} and is reached only from {@code ClientHooks.extractScreen}
 *       (twice: once per entry of the screen-layer stack, once for the active screen).</li>
 * </ul>
 *
 * <p>Leaving the injector where upstream wrote it would resolve zero times, and this module's config
 * is {@code required: true} with {@code injectors.defaultRequire = 1}, so that is a fatal launch
 * failure - not a silent loss. Moving it is therefore the only faithful option; it is not an
 * approximation.
 *
 * <h2>Why the moment and the arguments are the same</h2>
 *
 * <p>{@code extractScreenInternal} posts NeoForge's {@code ScreenEvent.Render.Pre}, calls
 * {@code Screen.extractRenderStateWithTooltipAndSubtitles(GuiGraphicsExtractor,IIF)V} unless a
 * listener cancelled it, then posts {@code ScreenEvent.Render.Post}. Wrapping that call fires
 * {@code ScreenEvents.beforeExtract} and {@code afterExtract} with the <b>same screen</b>, the
 * <b>same four arguments</b> and the <b>same pair of moments</b> as upstream's wrap did, and - as
 * upstream's did - it fires them only when the extraction really happens. Bridging NeoForge's
 * {@code Render.Pre}/{@code Render.Post} instead would fire {@code afterExtract} even for a screen
 * whose extraction a NeoForge listener had cancelled, which upstream's own injector cannot do; that
 * is why this is a retarget and not a host-event bridge.
 *
 * <p>One consequence is stated rather than hidden, because it is observable: the wrap fires once per
 * screen the host extracts, which on this host includes every screen on
 * {@code Gui.screenLayers} as well as the active one, because {@code ClientHooks.extractScreen}
 * extracts each of them through the same method. Upstream's single wrap fired once per
 * {@code Gui.extractRenderState} call, i.e. for the active screen only. The event's own contract -
 * "a screen is being extracted" - is met in both cases for the screen whose extraction the callback
 * brackets.
 */
@Mixin(ClientHooks.class)
public class HostScreenRenderMixin {

	@WrapOperation(
			method = "extractScreenInternal(Lnet/minecraft/client/gui/screens/Screen;Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/screens/Screen;extractRenderStateWithTooltipAndSubtitles(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V"),
			require = 1
	)
	private static void onExtractScreen(Screen currentScreen, GuiGraphicsExtractor graphics, int mouseX, int mouseY,
			float tickDelta, Operation<Void> operation) {
		ScreenEvents.beforeExtract(currentScreen).invoker().beforeExtract(currentScreen, graphics, mouseX, mouseY, tickDelta);
		operation.call(currentScreen, graphics, mouseX, mouseY, tickDelta);
		ScreenEvents.afterExtract(currentScreen).invoker().afterExtract(currentScreen, graphics, mouseX, mouseY, tickDelta);
	}
}
