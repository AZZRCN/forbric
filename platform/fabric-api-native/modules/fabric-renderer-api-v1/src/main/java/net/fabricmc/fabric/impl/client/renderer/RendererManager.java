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

package net.fabricmc.fabric.impl.client.renderer;

import net.fabricmc.fabric.api.client.renderer.v1.Renderer;

public final class RendererManager {
	private static Renderer activeRenderer;

	private RendererManager() {
	}

	public static Renderer getRenderer() {
		if (activeRenderer == null) {
			// A NAMED refusal rather than a bare UnsupportedOperationException, because this throw comes
			// out of net.minecraft.client.renderer.chunk.SectionCompiler's compile hook - i.e. from the
			// section-compile WORKER thread, where a stack trace with no name on it reads as a crash in
			// Minecraft rather than as a Fabric API module saying by name what it does not provide.
			// MEASURED on a live client: this fires on the first non-empty chunk compile when no
			// plug-in has registered, and the crash description is "Batching sections".
			throw new UnsupportedOperationException("NATIVE-REFUSAL fabric-renderer-api-v1"
					+ " no-fallback-renderer: no rendering plug-in has been registered, and this host has"
					+ " no fallback FRAPI renderer. Fabric's fallback is fabric-renderer-indigo, a SEPARATE"
					+ " Fabric API module that Forbric does not implement; this module ships the plug-in"
					+ " seam (Renderer.register / Renderer.get) and no plug-in of its own, because a"
					+ " built-in renderer here would be an indigo and would compete with Sodium, which is"
					+ " itself the plug-in declared by"
					+ " \"fabric-renderer-api-v1:contains_renderer\": true. A no-op fallback was rejected:"
					+ " it would draw a plausible but wrong picture instead of failing by name. With Sodium"
					+ " installed this cannot happen - SodiumRegistrar calls Renderer.register first.");
		}

		return activeRenderer;
	}

	public static void registerRenderer(Renderer renderer) {
		if (renderer == null) {
			throw new NullPointerException("Attempted to register a null rendering plug-in. This is not supported.");
		}

		if (activeRenderer != null) {
			throw new UnsupportedOperationException("Attempted to register a second rendering plug-in. Multiple rendering plug-ins are not supported.");
		}

		activeRenderer = renderer;
	}

	/**
	 * Whether a plug-in has been registered yet.
	 *
	 * <p><b>The one member this module ADDS to upstream's source, and why.</b> This module's whole
	 * published purpose is that a renderer plug-in (Sodium is the one that exists) calls
	 * {@code Renderer.register} and then answers {@code Renderer.get}. The guard in
	 * {@link NativeBootstrap} has to drive BOTH refusals upstream's manager makes - "null is
	 * refused" and "a second plug-in is refused" - without consuming the single registration slot,
	 * because consuming it would stop Sodium from registering at all. Which of the two is drivable
	 * depends on whether a plug-in is already registered, and that is exactly the fact this accessor
	 * answers.
	 *
	 * <p>It lives in {@code net.fabricmc.fabric.impl.client.renderer}, which is NOT this module's
	 * published surface: {@code api-surface.txt} lists
	 * {@code net.fabricmc.fabric.api.client.renderer.v1}, so upstream's member comparison and the
	 * generic-signature comparison both ignore it, and a mod cannot reach it by accident. Same shape
	 * as the menu module's {@code Networking.populatedCodecCount()}.
	 */
	public static boolean isRendererRegistered() {
		return activeRenderer != null;
	}

	/** The registered plug-in's class name, or {@code "(none)"}. Diagnostic; see {@link #isRendererRegistered()}. */
	public static String activeRendererName() {
		return activeRenderer == null ? "(none)" : activeRenderer.getClass().getName();
	}
}
