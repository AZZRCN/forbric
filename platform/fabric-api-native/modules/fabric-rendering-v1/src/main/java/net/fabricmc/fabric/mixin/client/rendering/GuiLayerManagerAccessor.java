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

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.neoforged.neoforge.client.gui.GuiLayerManager;

/**
 * Reads the host's live HUD layer list.
 *
 * <p>This accessor exists because NeoForge's layer pipeline is APPEND-ONLY through its public API:
 * {@code GuiLayerManager.add(Identifier, GuiLayer, BooleanSupplier)} appends, and
 * {@code RegisterGuiLayersEvent} hands mods the raw list only from inside
 * {@code GuiLayerManager.initModdedLayers()}, which posts it on FML's <b>mod</b> event bus
 * ({@code ModLoader.postEvent}). Forbric has no mod-event-bus facility, so this module cannot be a
 * listener of that event - and it does not need to be: it replaces the host's layer objects in place,
 * at their own positions, after the host has finished registering them. Reading the field directly is
 * the whole of what that needs, and an {@code @Accessor} is the declared, type-checked way to do it
 * - unlike reflection, a rename on the host fails the transform loudly.
 */
@Mixin(GuiLayerManager.class)
public interface GuiLayerManagerAccessor {
	@Accessor("layers")
	List<GuiLayerManager.NamedLayer> fabric$layers();
}
