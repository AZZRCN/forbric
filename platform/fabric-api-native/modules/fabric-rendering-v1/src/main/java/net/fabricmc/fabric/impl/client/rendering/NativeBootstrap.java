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

package net.fabricmc.fabric.impl.client.rendering;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.impl.client.rendering.hud.HudLayerBridge;

/**
 * This module's client entrypoint, and the one place it measures that it is really armed.
 *
 * <p>Upstream has no such entrypoint: on Fabric this module's whole host integration is its class
 * tweaker plus its mixins, and a mis-applied directive there fails as a {@code ClassCastException} or
 * an {@code IncompatibleClassChangeError} somewhere in a renderer, with no line of this module in the
 * trace. Declaring a {@code client} entrypoint is deliberate for the same reason the other native
 * modules declare a {@code main} one - it is the only moment at which the loaded classes can be
 * asked, and the answer is printed rather than assumed.
 *
 * <p>What is measured here, and why each measurement is the one that matters, is
 * {@link RenderingBridgeGuard}'s four rules. What is printed here and cannot be measured are the two
 * refusals and the two divergences, because a reader must be able to tell "none" from "forgot to say".
 *
 * <p>A failure throws {@code IllegalStateException} whose message starts with
 * {@code FORBRIC-RENDERING-BRIDGE-NOT-ARMED}, out of the module's {@code client} entrypoint, which
 * Forbric reports as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
 */
public class NativeBootstrap implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		System.out.println("[Forbric] fabric-rendering-v1 native: installing; classLoader="
				+ NativeBootstrap.class.getClassLoader());

		RenderingBridgeGuard.verify();

		// Two refusals. Each names the thing refused, the measurement behind it, and what would
		// instead have been an approximation.
		System.out.println("NATIVE-REFUSAL fabric-rendering-v1 hud-spectator-menu-root: a mod that"
				+ " attaches to, replaces or removes VanillaHudElements.SPECTATOR_MENU is refused at the"
				+ " moment of the call, not at render time. MEASURED:"
				+ " net.neoforged.neoforge.client.gui.VanillaGuiLayers has 24 constants and none of them"
				+ " is a spectator menu - NeoForge folded SpectatorGui.extractHotbar into"
				+ " VanillaGuiLayers.HOTBAR, whose extractHotbar chooses the spectator or the item hotbar"
				+ " by game mode. Upstream keeps them as two roots which are mutually exclusive by game"
				+ " mode, so mapping SPECTATOR_MENU onto HOTBAR would silently render a mod's layer for"
				+ " the ITEM hotbar as well. Refused by name; the operation is dropped loudly instead of"
				+ " doing something that looks like it worked.");
		System.out.println("NATIVE-REFUSAL fabric-rendering-v1 debug-options-search-and-sort: upstream's"
				+ " two injectors in DebugOptionsScreenOptionListMixin are DELETED here, and the"
				+ " behaviour they provided is the host's. MEASURED, from the deployed class:"
				+ " OptionList.updateSearch's loop body is behind `if(false)` in"
				+ " DebugOptionsScreen.java.patch, and javac folds an untaken constant branch away, so"
				+ " `String.contains` occurs 0x in the patched method (MixinScope: 1x vanilla / 0x"
				+ " patched); and OptionList.COMPARATOR is written in <clinit> and has no getstatic"
				+ " anywhere in the class, so the method `lambda$static$0` that the sort redirect"
				+ " targets is unreachable. NeoForge's replacement,"
				+ " ClientHooks.updateDebugScreenEntriesForSearch, searches the namespace OR the path"
				+ " (and the full id when the query contains ':') and sorts with"
				+ " CommonHooks.CMP_BY_NAMESPACE_VANILLA_FIRST - the same two behaviours at the same"
				+ " moment. Nothing is approximated; two injectors aimed at deleted code are removed.");

		// Two runtime divergences. Neither is a lost hook: both are places where the module IS wired
		// and does fire, but the occasion differs from upstream's and a mod author must be told.
		System.out.println("NATIVE-DIVERGENCE fabric-rendering-v1 hud-root-draw-order: four Fabric roots"
				+ " are drawn in a different order relative to their neighbours on this host than"
				+ " VanillaHudElements declares, because NeoForge split the status-bar block into"
				+ " separate named layers and registered them in its own order. The vanilla picture is"
				+ " NeoForge's either way - every vanilla layer object is reused verbatim - but a layer"
				+ " attached to one of these four lands at a different neighbour. Measured: (1)"
				+ " health_bar/armor_bar - vanilla pushes profiler section \"armor\" before \"health\","
				+ " so on Fabric the armour is drawn first, while VanillaGuiLayers registers"
				+ " PLAYER_HEALTH before ARMOR_LEVEL; (2) mount_health/air_bar - Fabric calls"
				+ " extractVehicleHealth after the whole health block, NeoForge registers VEHICLE_HEALTH"
				+ " before AIR_LEVEL; (3) info_bar agrees with NeoForge's"
				+ " CONTEXTUAL_INFO_BAR_BACKGROUND and is listed only so the table cannot drift.");
		System.out.println("NATIVE-DIVERGENCE fabric-rendering-v1 hud-adjacent-condition-is-the-hosts:"
				+ " a Fabric layer attached next to a vanilla root inherits THAT HOST LAYER's render"
				+ " condition, because a GuiLayerManager layer's condition is baked into the lambda the"
				+ " host registered and cannot be read back out of it (there is no accessor). For 21 of"
				+ " the 22 roots this is exactly upstream's condition. For FOOD_BAR, EXPERIENCE_LEVEL,"
				+ " HELD_ITEM_TOOLTIP and SPECTATOR_TOOLTIP upstream's neighbour inherits a narrower"
				+ " condition - 'vehicleHearts == 0', 'hasExperience() && experienceLevel > 0',"
				+ " 'gameMode != SPECTATOR' - because upstream wraps the INNER call, while this bridge"
				+ " gates the whole root with the host's own outer condition. A layer attached to one of"
				+ " those four can therefore render in a frame where upstream would not have drawn it."
				+ " This is a declared divergence, not a reproduced semantic.");

		System.out.println("NATIVE-DIVERGENCE fabric-rendering-v1 hud-layer-host-identity: the Fabric HUD"
				+ " roots are hosted by NeoForge's own GuiLayerManager layers rather than by wrapped"
				+ " calls inside Hud.extractRenderState. Consequently a NeoForge listener of"
				+ " RenderGuiLayerEvent sees one event per Fabric ROOT rather than one per Fabric layer,"
				+ " and a NeoForge mod that calls GuiLayerManager.add* on the same manager competes with"
				+ " the same list. No Fabric API member changes: HudElementRegistry, VanillaHudElements,"
				+ " HudElement, HudStatusBarHeightRegistry and StatusBarHeightProvider are upstream's"
				+ " bytes and upstream's semantics.");

		System.out.println("NATIVE-DIVERGENCE fabric-rendering-v1 pip-factory-probe-renderer:"
				+ " PictureInPictureRendererRegistry.Factory carries no render state class, so"
				+ " PictureInPictureBridge discovers it the way upstream did - by creating ONE renderer per"
				+ " registered factory and reading getRenderStateClass() - and then registers a host"
				+ " Supplier that creates the renderers NeoForge's own pool actually uses. Upstream KEEPS"
				+ " its probe renderer, because on Fabric that renderer IS the one the vanilla map holds;"
				+ " this bridge DISCARDS it, so a Fabric Factory is invoked one extra time per registration"
				+ " here. Observable consequence: a Factory that counts its invocations, or that returns"
				+ " renderers of differing state classes across calls, behaves differently on this host.");

		System.out.println("[Forbric] fabric-rendering-v1 native: refusals: 2, divergences: 4 (printed"
				+ " above); the spectator-menu root is refused at the moment a mod calls"
				+ " " + VanillaHudElements.class.getName() + ".SPECTATOR_MENU through HudElementRegistry");
		System.out.println("[Forbric] fabric-rendering-v1 native: bridge guard PASSED");
		System.out.println("[Forbric] fabric-rendering-v1 native: installed");
	}
}
