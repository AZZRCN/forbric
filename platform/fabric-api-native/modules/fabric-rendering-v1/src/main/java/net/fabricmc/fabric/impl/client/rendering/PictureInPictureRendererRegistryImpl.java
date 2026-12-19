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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.VisibleForTesting;
import org.jspecify.annotations.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.pip.GuiBannerResultRenderer;
import net.minecraft.client.gui.render.pip.GuiBookModelRenderer;
import net.minecraft.client.gui.render.pip.GuiEntityRenderer;
import net.minecraft.client.gui.render.pip.GuiProfilerChartRenderer;
import net.minecraft.client.gui.render.pip.GuiSkinRenderer;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.state.gui.pip.GuiBannerResultRenderState;
import net.minecraft.client.renderer.state.gui.pip.GuiBookModelRenderState;
import net.minecraft.client.renderer.state.gui.pip.GuiEntityRenderState;
import net.minecraft.client.renderer.state.gui.pip.GuiProfilerChartRenderState;
import net.minecraft.client.renderer.state.gui.pip.GuiSkinRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;

import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;

public final class PictureInPictureRendererRegistryImpl {
	private static final List<PictureInPictureRendererRegistry.Factory> FACTORIES = new ArrayList<>();
	private static final Map<Class<? extends PictureInPictureRenderState>, PictureInPictureRendererRegistry.Factory> REGISTERED_FACTORIES = new HashMap<>();
	private static boolean frozen;

	private PictureInPictureRendererRegistryImpl() {
	}

	public static void register(PictureInPictureRendererRegistry.Factory factory) {
		FACTORIES.add(factory);
		if (frozen) {
			// Upstream throws here. A compatibility layer reaches this path whenever a mod registers from
			// an entrypoint that runs after the renderer map was built (measured: SkyHanni's main
			// entrypoint). The factory is kept so a later collection sees it; aborting the mod's whole
			// initialisation for one renderer registration is not proportionate.
			System.out.println("[Forbric] fabric-rendering-v1 native: late picture-in-picture factory kept"
					+ " after GuiRenderer initialisation (compatibility path)");
		}
	}

	/**
	 * The factories a mod registered, in registration order, for the host-side bridge to re-host.
	 *
	 * <p>Forbric source adaptation. Upstream reaches this list only from {@link #onReady}, because on
	 * Fabric the registry owns the map the renderers live in. On this host the registry is the
	 * constructor argument NeoForge's {@code ClientHooks.gatherPictureInPictureRenderers} builds, so
	 * {@code PictureInPictureBridge} needs the factories before that list is handed to the
	 * {@code GuiRenderer} constructor. The list, its order and its contents are upstream's.
	 */
	public static List<PictureInPictureRendererRegistry.Factory> factories() {
		return FACTORIES;
	}

	/**
	 * Closes registration at the same moment upstream does - when the host is building the renderer
	 * list. Forbric source adaptation; see {@link #factories()}.
	 */
	public static void freeze() {
		frozen = true;
	}

	// Called after the vanilla PiP renderers are created.
	public static void onReady(Minecraft client, Map<Class<? extends PictureInPictureRenderState>, PictureInPictureRenderer<?>> specialElementRenderers) {
		frozen = true;

		registerVanillaFactories();

		ContextImpl context = new ContextImpl(client);

		for (PictureInPictureRendererRegistry.Factory factory : FACTORIES) {
			PictureInPictureRenderer<?> elementRenderer = factory.createRenderer(context);
			specialElementRenderers.put(elementRenderer.getRenderStateClass(), elementRenderer);
			REGISTERED_FACTORIES.put(elementRenderer.getRenderStateClass(), factory);
		}
	}

	// null for render states registered outside FAPI
	@Nullable
	public static <S extends PictureInPictureRenderState> PictureInPictureRenderer<S> createNewRenderer(S state, Minecraft client) {
		PictureInPictureRendererRegistry.Factory factory = REGISTERED_FACTORIES.get(state.getClass());
		return factory == null ? null : (PictureInPictureRenderer<S>) factory.createRenderer(new ContextImpl(client));
	}

	private static void registerVanillaFactories() {
		// Vanilla creates its picture in picture renderers in the GameRenderer constructor
		REGISTERED_FACTORIES.put(GuiEntityRenderState.class, context -> new GuiEntityRenderer(context.minecraft().getEntityRenderDispatcher()));
		REGISTERED_FACTORIES.put(GuiSkinRenderState.class, context -> new GuiSkinRenderer());
		REGISTERED_FACTORIES.put(GuiBookModelRenderState.class, context -> new GuiBookModelRenderer());
		REGISTERED_FACTORIES.put(GuiBannerResultRenderState.class, context -> new GuiBannerResultRenderer(context.minecraft().getAtlasManager()));
		REGISTERED_FACTORIES.put(GuiProfilerChartRenderState.class, context -> new GuiProfilerChartRenderer());
	}

	@VisibleForTesting
	public static Collection<Class<? extends PictureInPictureRenderState>> getRegisteredFactoryStateClasses() {
		return REGISTERED_FACTORIES.keySet();
	}

	record ContextImpl(Minecraft minecraft) implements PictureInPictureRendererRegistry.Context { }
}
