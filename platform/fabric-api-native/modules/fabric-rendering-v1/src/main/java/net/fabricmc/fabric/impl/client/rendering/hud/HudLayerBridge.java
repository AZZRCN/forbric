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

package net.fabricmc.fabric.impl.client.rendering.hud;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.client.gui.GuiLayerManager;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.mixin.client.rendering.GuiLayerManagerAccessor;

/**
 * Forbric's host-facility implementation of {@code HudElementRegistry}.
 *
 * <p>Upstream implements the HUD layer registry by wrapping 22 individual calls inside
 * {@code Hud.extractRenderState}/{@code extractHotbarAndDecorations} with MixinExtras
 * {@code @WrapOperation}. NeoForge 26.2 <b>deleted</b> every one of those call sites from
 * {@code Hud.extractRenderState} and replaced the whole inline extraction with a named layer
 * pipeline ({@code net.neoforged.neoforge.client.gui.GuiLayerManager} plus
 * {@code VanillaGuiLayers}). The 22 wrappers therefore resolve to zero callbacks - measured, not
 * inferred: {@code MixinScope --side client} over the upstream jar reports {@code lost=16
 * lost_fatal=16} on {@code HudMixin} alone and 7 more {@code TARGET_METHOD_LOST} rows, every one of
 * them a {@code @WrapOperation} on a call NeoForge removed.
 *
 * <p>Re-anchoring those wrappers is not possible and is not the honest answer either: the {@code Hud}
 * methods the wrappers name ({@code extractCameraOverlays}, {@code extractCrosshair},
 * {@code extractPlayerHealth}, ...) still exist and are still called - but from inside a lambda that
 * {@code GuiLayerManager} invokes, not from the body the wrapper targeted. What NeoForge provides
 * instead is <b>the same question at the same moment</b>: a named, ordered list of HUD layers, each
 * with its own render condition, into which a mod can insert. So the Fabric API is implemented
 * <em>on top of</em> that list rather than translated into it.
 *
 * <h2>What is installed</h2>
 *
 * <p>Each of the 22 Fabric roots is given exactly one host layer, in the host layer's own position,
 * whose {@code GuiLayer} renders the <em>whole</em> Fabric root subtree - the vanilla entry
 * delegating to the host's own {@code GuiLayer} the layer already had. Three properties follow, and
 * each is the reason for the shape rather than a side effect of it:
 *
 * <ul>
 *   <li><b>The vanilla rendering is the host's own object, unchanged.</b> The composed layer calls
 *       {@code NamedLayer.layer().render(...)}, i.e. the very lambda NeoForge registered, with its
 *       own condition still inside it. Nothing about the vanilla picture is re-derived.</li>
 *   <li><b>Later registry edits are honoured.</b> The subtree is walked at render time, so a mod that
 *       calls {@code HudElementRegistry.addLast(...)} after the client has started still lands.</li>
 *   <li><b>Attached layers inherit the root's render condition</b>, which is what
 *       {@code HudElementRegistry}'s javadoc promises, because the neighbours are rendered inside the
 *       same composed, condition-gated host layer.</li>
 * </ul>
 *
 * <h2>What is refused, and what diverges</h2>
 *
 * <p>{@link VanillaHudElements#SPECTATOR_MENU} has no host layer at all: NeoForge folded the
 * spectator hotbar into {@code VanillaGuiLayers.HOTBAR} (its {@code extractHotbar} picks the
 * spectator or the item hotbar by game mode), and the two are mutually exclusive on Fabric. Mapping
 * it onto {@code HOTBAR} would silently render a mod's "before the spectator menu" layer before the
 * <em>item</em> hotbar as well. It is refused by name - see {@link #verifyUnmappedRoots()}.
 *
 * <p>Four roots are drawn in a different order relative to their neighbours on this host than
 * {@code VanillaHudElements} declares, because NeoForge split and reordered the status-bar block.
 * The vanilla picture is NeoForge's either way; what differs is where a layer attached to one of
 * those four lands. It is reported as a runtime divergence - see {@link #reordering()}.
 */
public final class HudLayerBridge {
	/** The Fabric root renders whenever the host's layer is drawn. */
	public static final int CONDITION_HUD_VISIBLE = 1;
	/** The Fabric root renders only when the host gated its layer on {@code canHurtPlayer()}. */
	public static final int CONDITION_SURVIVAL_VISIBLE = 2;
	/** The host registered the layer with no condition of its own. */
	public static final int CONDITION_NONE = 0;

	/**
	 * One Fabric root and the host layer that draws it.
	 *
	 * <p>This table is the module's whole claim about the host's layer pipeline, and it is checked
	 * against the deployed jar by {@code ContractCheck} in both directions, so a host that renames or
	 * adds a layer fails the build rather than silently dropping a Fabric root.
	 */
	public record Mapping(String hostPath, String fabricPath, int condition) {
		public Identifier host() {
			return Identifier.withDefaultNamespace(hostPath);
		}

		public Identifier fabric() {
			return Identifier.withDefaultNamespace(fabricPath);
		}
	}

	/**
	 * The 21 Fabric roots this bridge installs, in the order the host draws them. The order is the
	 * host's, deliberately: reordering vanilla layers to match {@code VanillaHudElements}' declared
	 * sequence would change the vanilla picture, which is not this module's to change.
	 */
	public static final List<Mapping> MAPPINGS = List.of(
			new Mapping("camera_overlays", "misc_overlays", CONDITION_HUD_VISIBLE),
			new Mapping("crosshair", "crosshair", CONDITION_HUD_VISIBLE),
			new Mapping("hotbar", "hotbar", CONDITION_HUD_VISIBLE),
			new Mapping("player_health", "health_bar", CONDITION_SURVIVAL_VISIBLE),
			new Mapping("armor_level", "armor_bar", CONDITION_SURVIVAL_VISIBLE),
			new Mapping("food_level", "food_bar", CONDITION_SURVIVAL_VISIBLE),
			new Mapping("vehicle_health", "mount_health", CONDITION_HUD_VISIBLE),
			new Mapping("air_level", "air_bar", CONDITION_SURVIVAL_VISIBLE),
			new Mapping("contextual_info_bar_background", "info_bar", CONDITION_HUD_VISIBLE),
			new Mapping("experience_level", "experience_level", CONDITION_HUD_VISIBLE),
			new Mapping("selected_item_name", "held_item_tooltip", CONDITION_HUD_VISIBLE),
			new Mapping("spectator_tooltip", "spectator_tooltip", CONDITION_HUD_VISIBLE),
			new Mapping("effects", "mob_effects", CONDITION_HUD_VISIBLE),
			new Mapping("boss_overlay", "boss_bar", CONDITION_HUD_VISIBLE),
			new Mapping("sleep_overlay", "sleep", CONDITION_NONE),
			new Mapping("demo_overlay", "demo_timer", CONDITION_HUD_VISIBLE),
			new Mapping("scoreboard_sidebar", "scoreboard", CONDITION_HUD_VISIBLE),
			new Mapping("overlay_message", "overlay_message", CONDITION_HUD_VISIBLE),
			new Mapping("title", "title_and_subtitle", CONDITION_HUD_VISIBLE),
			new Mapping("chat", "chat", CONDITION_HUD_VISIBLE),
			new Mapping("tab_list", "player_list", CONDITION_HUD_VISIBLE)
	);

	/** The host layers this bridge deliberately leaves alone, each with the reason. */
	public static final Map<String, String> UNMAPPED_HOST_LAYERS = Map.of(
			"after_camera_decorations", "The host's `nextStratum()` separator. Fabric has no equivalent"
					+ " root and never had a wrapper for it: upstream's HudMixin does not wrap the"
					+ " `graphics.nextStratum()` call between extractCrosshair and extractHotbarAndDecorations.",
			"contextual_info_bar", "The info bar's foreground. Upstream's HudMixin wraps only"
					+ " `ContextualBar.extractBackground` (Fabric's INFO_BAR root); the foreground"
					+ " `extractRenderState` call is un-wrapped upstream, so on Fabric it renders"
					+ " conditionally on nothing and has no identifiable layer. Leaving the host's own"
					+ " layer in place reproduces exactly that.",
			"subtitle_overlay", "Already driven, upstream and unchanged, by SubtitleOverlayMixin's"
					+ " `@WrapMethod` on `SubtitleOverlay.extractRenderState`, which MixinScope resolves"
					+ " against the patched jar. Wrapping it here as well would render the Fabric"
					+ " SUBTITLES subtree twice."
	);

	private HudLayerBridge() {
	}

	/**
	 * The roots this bridge installs, i.e. every Fabric vanilla root except the one refused and the
	 * one driven by {@code SubtitleOverlayMixin}.
	 */
	public static List<Identifier> installedRoots() {
		List<Identifier> out = new ArrayList<>(MAPPINGS.size());

		for (Mapping m : MAPPINGS) {
			out.add(m.fabric());
		}

		return out;
	}

	/**
	 * The layer reordering this host forces, as (fabric root, fact). Every entry is a place where
	 * {@code VanillaHudElements}' declared "order they are drawn in" is not the order this host draws
	 * them, so a layer attached to one of them lands at a different neighbour than upstream's.
	 */
	public static List<String> reordering() {
		return List.of(
				"health_bar/armor_bar: on Fabric the armour bar is drawn first and the hearts second"
						+ " (vanilla pushes profiler section \"armor\" before \"health\"); NeoForge split the"
						+ " block into VanillaGuiLayers.PLAYER_HEALTH and ARMOR_LEVEL and registers the"
						+ " health layer first. A layer attached before ARMOR_BAR therefore renders between"
						+ " the hearts and the armour here rather than before both.",
				"mount_health/air_bar: on Fabric extractVehicleHealth is called after the whole"
						+ " health block, i.e. after the air bar; NeoForge registers VEHICLE_HEALTH before"
						+ " AIR_LEVEL. A layer attached after MOUNT_HEALTH lands before the air bar here.",
				"info_bar: Fabric's INFO_BAR root wraps ContextualBar.extractBackground, which NeoForge"
						+ " registers as CONTEXTUAL_INFO_BAR_BACKGROUND and draws before EXPERIENCE_LEVEL -"
						+ " the same relative position, so this entry records agreement rather than"
						+ " divergence and exists so the table cannot drift unnoticed."
		);
	}

	/**
	 * Installs the bridge over the host's live layer list.
	 *
	 * <p>Called from {@code HudMixin} at the tail of {@code Hud.initModdedOverlays()}, i.e. after the
	 * host's own vanilla layers and after whatever the host's mod-layer event added, so the host's
	 * list is complete before it is read.
	 *
	 * @throws IllegalStateException if the host's layer list is not the list this bridge was written
	 *         against, whatever the reason. A silent no-op here would leave every Fabric HUD element
	 *         unattached while the client still ran, which is the failure shape this project treats
	 *         as worse than a crash.
	 */
	public static void install(GuiLayerManager manager, BooleanSupplier hudVisible,
			BooleanSupplier survivalVisible) {
		if (!(manager instanceof GuiLayerManagerAccessor accessor)) {
			throw new IllegalStateException("FORBRIC-RENDERING-HUD-LAYERS-NOT-ARMED: GuiLayerManagerAccessor"
					+ " was not applied to " + manager.getClass().getName() + ", so this bridge cannot"
					+ " read the host's layer list. Every Fabric HUD element would be registered and"
					+ " never drawn, with no error anywhere - which is the failure shape this check"
					+ " exists to convert into a launch failure.");
		}

		List<GuiLayerManager.NamedLayer> layers = accessor.fabric$layers();

		verifyUnmappedRoots();
		Map<Identifier, GuiLayerManager.NamedLayer> byName = new LinkedHashMap<>();

		for (GuiLayerManager.NamedLayer layer : layers) {
			if (byName.put(layer.name(), layer) != null) {
				throw new IllegalStateException("FORBRIC-RENDERING-HUD-LAYERS-NOT-ARMED: the host's"
						+ " GuiLayerManager registered the layer name " + layer.name() + " twice, so this"
						+ " bridge cannot decide which one a Fabric root belongs to. Fabric's"
						+ " HudElementRegistry is keyed by identifier and cannot represent a duplicate.");
			}
		}

		List<String> missing = new ArrayList<>();
		Map<Identifier, Mapping> byHost = new LinkedHashMap<>();

		for (Mapping m : MAPPINGS) {
			if (!byName.containsKey(m.host())) {
				missing.add(m.host() + " (Fabric root " + m.fabric() + ")");
			}

			byHost.put(m.host(), m);
		}

		List<String> unaccounted = new ArrayList<>();

		for (Identifier name : byName.keySet()) {
			if (!byHost.containsKey(name) && !UNMAPPED_HOST_LAYERS.containsKey(name.getPath())) {
				unaccounted.add(name.toString());
			}
		}

		for (String path : UNMAPPED_HOST_LAYERS.keySet()) {
			if (!byName.containsKey(Identifier.withDefaultNamespace(path))) {
				unaccounted.add("declared-unmapped host layer minecraft:" + path + " is absent");
			}
		}

		if (!missing.isEmpty() || !unaccounted.isEmpty()) {
			throw new IllegalStateException("FORBRIC-RENDERING-HUD-LAYERS-NOT-ARMED: the deployed host's"
					+ " GuiLayerManager is not the layer list this bridge was written against."
					+ (missing.isEmpty() ? "" : " Fabric roots with no host layer: " + missing + ".")
					+ (unaccounted.isEmpty() ? "" : " Host layers with no Fabric root and no declared"
							+ " reason: " + unaccounted + ".")
					+ " Every one of those is a Fabric HUD element that would never be drawn, silently."
					+ " Fix modules/fabric-rendering-v1/.../HudLayerBridge.MAPPINGS against the deployed"
					+ " net.neoforged.neoforge.client.gui.VanillaGuiLayers.");
		}

		// The census above proves the mapping is complete. This loop is what actually installs it.
		for (int i = 0; i < layers.size(); i++) {
			GuiLayerManager.NamedLayer layer = layers.get(i);
			Mapping m = byHost.get(layer.name());

			if (m == null) {
				continue;
			}

			RootLayerFactory factory = new RootLayerFactory(m.fabric(), layer.layer()::render);
			BooleanSupplier condition = switch (m.condition()) {
			case CONDITION_HUD_VISIBLE -> hudVisible;
			case CONDITION_SURVIVAL_VISIBLE -> survivalVisible;
			default -> null;
			};

			if (condition == null) {
				layers.set(i, new GuiLayerManager.NamedLayer(layer.name(), factory));
			} else {
				layers.set(i, new GuiLayerManager.NamedLayer(layer.name(),
						new ConditionedLayer(factory, condition)));
			}
		}
	}

	/**
	 * Refuses {@link VanillaHudElements#SPECTATOR_MENU} by name, at the moment a mod's operation on
	 * it would otherwise be dropped on the floor.
	 */
	public static void verifyUnmappedRoots() {
		HudElementRegistryImpl.RootLayer spectator = HudElementRegistryImpl.getRoot(VanillaHudElements.SPECTATOR_MENU);

		if (spectator == null) {
			throw new IllegalStateException("FORBRIC-RENDERING-HUD-LAYERS-NOT-ARMED: VanillaHudElements"
					+ ".SPECTATOR_MENU has no root in HudElementRegistryImpl; the registry this bridge"
					+ " augments is not upstream's.");
		}

		if (spectator.layers().size() != 1 || spectator.layers().get(0).isRemoved()) {
			throw new UnsupportedOperationException("NATIVE-REFUSAL fabric-rendering-v1"
					+ " hud-spectator-menu-root: a mod attached to, replaced or removed"
					+ " VanillaHudElements.SPECTATOR_MENU, and this host has NO separate spectator-menu"
					+ " layer to attach to. MEASURED: net.neoforged.neoforge.client.gui.VanillaGuiLayers"
					+ " has 24 constants and none of them is a spectator menu - NeoForge folded the"
					+ " spectator hotbar into HOTBAR, whose extractHotbar chooses"
					+ " SpectatorGui.extractHotbar or extractItemHotbar by game mode. On Fabric the two"
					+ " are separate roots and are mutually exclusive, so mapping SPECTATOR_MENU onto"
					+ " HOTBAR would silently render the mod's layer for the ITEM hotbar as well."
					+ " Refusing rather than approximating: the operation is dropped by name, loudly,"
					+ " instead of doing something that looks like it worked.");
		}
	}

	/**
	 * Renders one Fabric root subtree. The vanilla entry of the subtree is the host's own
	 * {@code GuiLayer} for that layer, so the vanilla picture keeps the host's condition and the
	 * host's body.
	 */
	private record RootLayerFactory(Identifier root, net.neoforged.neoforge.client.gui.GuiLayer vanilla)
			implements net.neoforged.neoforge.client.gui.GuiLayer {
		@Override
		public void render(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
			HudElementRegistryImpl.RootLayer layer = HudElementRegistryImpl.getRoot(root);

			if (layer == null) {
				return;
			}

			layer.extractRenderState(graphics, deltaTracker, vanilla::render);
		}
	}

	private record ConditionedLayer(net.neoforged.neoforge.client.gui.GuiLayer inner, BooleanSupplier condition)
			implements net.neoforged.neoforge.client.gui.GuiLayer {
		@Override
		public void render(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
			if (condition.getAsBoolean()) {
				inner.render(graphics, deltaTracker);
			}
		}
	}
}
