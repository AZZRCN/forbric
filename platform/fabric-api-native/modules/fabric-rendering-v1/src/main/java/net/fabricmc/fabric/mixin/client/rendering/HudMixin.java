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

import java.util.function.BooleanSupplier;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.neoforged.neoforge.client.gui.GuiLayerManager;

import net.fabricmc.fabric.impl.client.rendering.hud.HudLayerBridge;

/**
 * Forbric's adaptation of upstream's {@code HudMixin}.
 *
 * <p><b>What upstream's version does, and why it cannot survive here.</b> Upstream's {@code HudMixin}
 * carries 22 MixinExtras {@code @WrapOperation}s, one per Fabric vanilla HUD root, each wrapping an
 * individual call inside {@code Hud.extractRenderState} or {@code Hud.extractHotbarAndDecorations}
 * and routing it through {@code HudElementRegistryImpl.getRoot(...)}. NeoForge 26.2 deleted all 22
 * call sites: {@code Hud.extractRenderState} now just calls
 * {@code layerManager.render(graphics, deltaTracker)}, and the bodies were split into one method per
 * layer and registered by name in {@code registerVanillaLayers()}.
 *
 * <p>Measured, not inferred: {@code MixinScope --side client} over upstream's own jar reports
 * {@code injectors=101 ok=36 lost=16 lost_fatal=16} with 15 of the 16 in {@code HudMixin} and 7
 * further {@code TARGET_METHOD_LOST} rows, every one of them one of these {@code @WrapOperation}s.
 * With the config's {@code injectors.defaultRequire = 1} each of those is a launch failure.
 *
 * <p><b>What replaces it.</b> The host already answers the same question at the same moment: a named,
 * ordered list of HUD layers with per-layer render conditions. {@link HudLayerBridge} splices each
 * Fabric root's subtree into its own host layer, at the host layer's own position, delegating the
 * vanilla entry to the host's own {@code GuiLayer}. The re-anchoring is done once, at the tail of
 * {@code Hud.initModdedOverlays()} - the point at which the host's list is complete and no longer
 * changes shape.
 *
 * <p>The 22 wrappers are therefore not reproduced, they are <b>obsoleted</b>: the mechanism they were
 * built on no longer exists, and the contract they existed to provide is provided by the host's own
 * pipeline. Nothing about the vanilla picture is re-derived - every vanilla layer is still the very
 * lambda NeoForge registered.
 */
@Mixin(Hud.class)
abstract class HudMixin {
	@Shadow
	@Final
	private Minecraft minecraft;

	@Shadow
	@Final
	private GuiLayerManager layerManager;

	@Inject(method = "initModdedOverlays", at = @At("TAIL"))
	private void fabric$installHudLayerBridge(CallbackInfo ci) {
		// The two conditions are the host's own, read from the host's own state rather than guessed.
		// Hud.isHidden() is public on the deployed class (javap: `public boolean isHidden();`), so
		// the first needs no shadow; the second is exactly the condition NeoForge's
		// Hud.registerVanillaLayers() uses for PLAYER_HEALTH, ARMOR_LEVEL, FOOD_LEVEL and AIR_LEVEL
		// (`() -> this.minecraft.gameMode.canHurtPlayer() && hudVisible.getAsBoolean()`).
		//
		// They are reconstructed because a GuiLayerManager layer's condition is baked into the
		// lambda the host registered and cannot be read back out of it - there is no accessor for
		// it. That is a real limitation and it is recorded as such: HudLayerBridge uses the host's
		// condition for the host's own layer (whose object it reuses verbatim), and this
		// reconstruction only for the Fabric layers attached NEIGHBOUR to it.
		Hud hud = (Hud) (Object) this;
		BooleanSupplier hudVisible = () -> !hud.isHidden();
		BooleanSupplier survivalVisible = () -> this.minecraft.gameMode.canHurtPlayer() && !hud.isHidden();
		HudLayerBridge.install(this.layerManager, hudVisible, survivalVisible);
	}
}
