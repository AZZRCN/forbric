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

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.client.resources.model.sprite.MaterialBaker;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;
import net.fabricmc.fabric.api.client.renderer.v1.model.FabricBlockStateModel;
import net.fabricmc.fabric.api.client.renderer.v1.model.FabricBlockStateModelPart;
import net.fabricmc.fabric.api.client.renderer.v1.model.FabricBlockStateModelSet;
import net.fabricmc.fabric.api.client.renderer.v1.render.FabricBlockModelRenderState;
import net.fabricmc.fabric.api.client.renderer.v1.render.FabricLayerRenderState;
import net.fabricmc.fabric.api.client.renderer.v1.render.FabricOrderedSubmitNodeCollector;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.FabricMaterialBaker;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.FabricPreparations;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.FabricTextureAtlas;

/**
 * This module's client entrypoint, and the one place it measures that it is really armed.
 *
 * <p>Upstream has no such entrypoint: on Fabric the module's whole host integration is its class
 * tweaker plus its mixins, and a mis-applied directive there fails as
 * {@code ClassCastException} or {@code IncompatibleClassChangeError} somewhere in a renderer, with
 * no line of this module in the trace. Declaring a {@code client} entrypoint is deliberate for the
 * same reason the other native modules declare a {@code main} one — it is the only moment at which
 * the loaded classes can be asked, and the answer is printed.
 *
 * <h2>What is measured, and why each measurement is the one that matters</h2>
 *
 * <ol>
 *   <li><b>Every {@code inject-interface} directive really took effect.</b> The guard reads the
 *       module's OWN {@code fabric-renderer-api-v1.classtweaker} out of its own jar - so it cannot
 *       drift from the directives that are shipped - and for each one requires
 *       {@code iface.isAssignableFrom(target)} on the loaded classes. Without this, a mod's
 *       {@code (FabricBlockStateModel) model} cast is simply a {@code ClassCastException}, and the
 *       host's call sites reach none of Fabric's context-widened methods.</li>
 *   <li><b>The two conflicting default methods are resolved, and CALLED.</b> {@code BlockStateModel}
 *       already inherits {@code createGeometryKey} and {@code particleMaterial(level,pos,state)} as
 *       defaults from NeoForge's {@code BlockStateModelExtension}, and Fabric's interface declares
 *       both again. A declaration check alone would not be enough, because the failure mode is at
 *       INVOKE time: two unrelated maximally-specific defaults make the class load, pass every
 *       member comparison, and throw {@code IncompatibleClassChangeError} on the first call. So the
 *       guard builds a plain {@code BlockStateModel} that overrides neither method and CALLS both.
 *       If either resolution is missing this throws, out of the entrypoint, naming the method.</li>
 *   <li><b>{@code RendererManager}'s two refusals.</b> This module's published purpose is that a
 *       renderer plug-in (Sodium is the one that exists) calls {@code Renderer.register} and then
 *       answers {@code Renderer.get()}. Both refusals are driven here, in whichever direction is
 *       available, and neither consumes the single registration slot: a null registration always
 *       throws, and a second registration always throws.</li>
 * </ol>
 *
 * <p>A failure throws {@code IllegalStateException} whose message starts with
 * {@code FORBRIC-RENDERER-BRIDGE-NOT-ARMED}, out of the module's {@code client} entrypoint, which
 * Forbric reports as {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
 */
public final class NativeBootstrap implements ClientModInitializer {
	private static final String REFUSAL_PREFIX = "FORBRIC-RENDERER-BRIDGE-NOT-ARMED: ";

	private static final String TWEAKER_RESOURCE = "/fabric-renderer-api-v1.classtweaker";

	private static volatile boolean installed;

	private NativeBootstrap() {
	}

	@Override
	public void onInitializeClient() {
		install();
	}

	/** Idempotent, and prints once per installation. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println("[Forbric] fabric-renderer-api-v1 native: installing; classLoader="
				+ loaderName(NativeBootstrap.class.getClassLoader()));

		verifyBridgesArmed();
		RendererDivergences.reportDeclared();
		Runtime.getRuntime().addShutdownHook(new Thread(RendererDivergences::printOnShutdown,
				"forbric-renderer-api-v1-divergence-ledger"));

		// The refusal that is NOT a member and therefore cannot appear in custom.forbric:native's
		// not-reproduced list. Printed unconditionally, because whether a plug-in will register is not
		// knowable at entrypoint time - and THAT is the reason the wording below is about the SEAM and
		// not about the outcome.
		//
		// CORRECTED 2026-10-08, because the text this replaces became FALSE the moment
		// fabric-renderer-indigo landed as module 32 and nothing here was updated with it. It said "the
		// fallback is fabric-renderer-indigo, ... is NOT implemented by Forbric" and "this host ships no
		// fallback either" and "A world can be ENTERED and is not rendered" - three claims that a live
		// client then contradicted, with the contradiction six lines further down the same log:
		//
		//   L1877  NATIVE-REFUSAL fabric-renderer-api-v1 no-fallback-renderer: ...
		//   L1883  [Indigo] Registering Indigo renderer!
		//
		// and that run ended NATIVE-FABRIC-CLIENT: PASS, with the world visible and the client stopping
		// cleanly 14 s later. A diagnostic that keeps announcing a gap after the gap is closed is worse
		// than no diagnostic, which is this project's own rule about checks that overstate themselves.
		System.out.println("NATIVE-REFUSAL fabric-renderer-api-v1 no-fallback-renderer: this module publishes"
				+ " the plug-in seam (Renderer.register / Renderer.get) and NO plug-in of its own, because a"
				+ " built-in renderer here would be an indigo - a complete chunk renderer - and it would"
				+ " compete with Sodium, which is itself the plug-in (\"fabric-renderer-api-v1:contains_renderer\":"
				+ " true). This line is printed BEFORE any entrypoint runs, so it states the seam and not the"
				+ " outcome: whether a plug-in registers is not knowable yet. WHAT ACTUALLY HAPPENS, measured"
				+ " on live clients on 2026-10-08 after fabric-renderer-indigo landed as this tree's 32nd"
				+ " module: with no other renderer present, fabric-renderer-indigo's client entrypoint runs and"
				+ " logs \"[Indigo] Registering Indigo renderer!\" six lines below this one, and the client"
				+ " renders; with Sodium present, that same entrypoint runs and logs \"[Indigo] Different"
				+ " rendering plugin detected; not applying Indigo.\", which is Indigo standing down correctly."
				+ " CONSEQUENCE if NOTHING registers one: the first non-empty chunk compile throws"
				+ " UnsupportedOperationException(\"NATIVE-REFUSAL fabric-renderer-api-v1 no-fallback-renderer:"
				+ " ...\") out of FRAPI's own SectionCompiler hook, from the section-compile worker thread, and"
				+ " the client dies with description \"Batching sections\" - a world can then be ENTERED and not"
				+ " rendered. Refused by name rather than approximated: a no-op fallback renderer would draw a"
				+ " plausible but wrong picture, which is worse than a named failure.");

		System.out.println("[Forbric] fabric-renderer-api-v1 native: bridge guard PASSED - on the loaded"
				+ " classes, every inject-interface directive this jar ships is measured to have taken effect,"
				+ " the two conflicting default methods on"
				+ " net.minecraft.client.renderer.block.dispatch.BlockStateModel are measured to be declared by"
				+ " BlockStateModel itself, and both were CALLED on a plain BlockStateModel without"
				+ " IncompatibleClassChangeError - which is the only measurement that can see a resolution"
				+ " failure, because two unrelated maximally-specific defaults still let the class load and"
				+ " every member comparison still passes");
		System.out.println("[Forbric] fabric-renderer-api-v1 native: installed");
	}

	/** The guard. Public so the acceptance harness can also call it, and named so a failure is greppable. */
	public static void verifyBridgesArmed() {
		verifyInterfaceInjections();
		verifyConflictingDefaultsResolved();
		verifyRendererManagerRefusals();
	}

	// ------------------------------------------------------------------
	// 1. every inject-interface directive in this jar's own class tweaker
	// ------------------------------------------------------------------

	private static void verifyInterfaceInjections() {
		List<String> directives = new ArrayList<>();

		try (InputStream in = NativeBootstrap.class.getResourceAsStream(TWEAKER_RESOURCE)) {
			if (in == null) {
				throw new IllegalStateException(REFUSAL_PREFIX + "this jar does not contain "
						+ TWEAKER_RESOURCE + ", so the nine interface injections it depends on are not shipped"
						+ " at all and no mod cast to FabricBlockStateModel can succeed.");
			}
			BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
			String line;

			while ((line = reader.readLine()) != null) {
				line = line.trim();

				if (line.contains("inject-interface")) {
					directives.add(line);
				}
			}
		} catch (java.io.IOException e) {
			throw new IllegalStateException(REFUSAL_PREFIX + "cannot read " + TWEAKER_RESOURCE, e);
		}

		if (directives.isEmpty()) {
			throw new IllegalStateException(REFUSAL_PREFIX + TWEAKER_RESOURCE
					+ " declares no inject-interface directive, which cannot be right: upstream's carries nine.");
		}

		for (String directive : directives) {
			String[] parts = directive.split("\\s+");

			if (parts.length < 3) {
				throw new IllegalStateException(REFUSAL_PREFIX + "cannot parse the class-tweaker directive '"
						+ directive + "'");
			}

			String targetName = parts[1].replace('/', '.');
			String ifaceName = parts[2].replace('/', '.');
			Class<?> target;
			Class<?> iface;

			try {
				target = Class.forName(targetName, false, NativeBootstrap.class.getClassLoader());
				iface = Class.forName(ifaceName, false, NativeBootstrap.class.getClassLoader());
			} catch (Throwable t) {
				throw new IllegalStateException(REFUSAL_PREFIX + "the class-tweaker directive '" + directive
						+ "' names a class that cannot be loaded: " + t, t);
			}

			if (!iface.isAssignableFrom(target)) {
				throw new IllegalStateException(REFUSAL_PREFIX + targetName + " does NOT implement "
						+ ifaceName + ", so the class tweaker's " + parts[0] + " directive did not take effect on"
						+ " the loaded interface. Every Fabric method that interface declares is therefore"
						+ " unreachable on a " + targetName + " reference, and a mod that casts a"
						+ " " + targetName + " to " + ifaceName + " gets a ClassCastException:"
						+ " [target loader=" + loaderName(target.getClassLoader())
						+ " interfaces=" + Arrays.toString(target.getInterfaces())
						+ " interface loader=" + loaderName(iface.getClassLoader()) + "]");
			}
		}

		System.out.println("[Forbric] fabric-renderer-api-v1 native: interface injections armed: all "
				+ directives.size() + " inject-interface directive(s) in " + TWEAKER_RESOURCE
				+ " are measured to have taken effect on the loaded classes");
	}

	// ------------------------------------------------------------------
	// 2. the two conflicting default methods, DECLARED and CALLED
	// ------------------------------------------------------------------

	private static void verifyConflictingDefaultsResolved() {
		String[][] pairs = {
				{ "createGeometryKey",
						"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
								+ "Lnet/minecraft/world/level/block/state/BlockState;"
								+ "Lnet/minecraft/util/RandomSource;)Ljava/lang/Object;" },
				{ "particleMaterial",
						"(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
								+ "Lnet/minecraft/world/level/block/state/BlockState;)"
								+ "Lnet/minecraft/client/resources/model/sprite/Material$Baked;" },
		};

		for (String[] pair : pairs) {
			Method declared = null;

			for (Method m : BlockStateModel.class.getDeclaredMethods()) {
				if (m.getName().equals(pair[0]) && m.getParameterCount() > 0) {
					declared = m;
					break;
				}
			}

			if (declared == null) {
				throw new IllegalStateException(REFUSAL_PREFIX
						+ "net.minecraft.client.renderer.block.dispatch.BlockStateModel does not DECLARE "
						+ pair[0] + pair[1] + ", so the two unrelated maximally-specific defaults Fabric's"
						+ " FabricBlockStateModel and NeoForge's BlockStateModelExtension both provide for that"
						+ " signature are still unresolved. The class loads and every member comparison passes,"
						+ " and the first call throws IncompatibleClassChangeError. BlockStateModelMixin's"
						+ " concrete declaration did not take effect on the loaded interface."
						+ " [interfaces=" + Arrays.toString(BlockStateModel.class.getInterfaces()) + "]");
			}
		}

		// The measurement a declaration check cannot make. This anonymous model overrides NEITHER
		// resolved method, so javac resolves both calls against BlockStateModel; at runtime they resolve
		// against whatever the loaded interface actually carries. Two unresolved defaults throw
		// IncompatibleClassChangeError here - inside this module, with this module's name in the message -
		// rather than somewhere in a renderer with no attribution.
		BlockStateModel probe = new BlockStateModel() {
			@Override
			public void collectParts(RandomSource random, List<BlockStateModelPart> out) {
				// nothing: this probe produces no geometry, and is never used for anything but the two calls
			}

			@Override
			public Material.Baked particleMaterial() {
				return null;
			}

			@Override
			public int materialFlags() {
				return 0;
			}
		};

		BlockAndTintGetter level = null;
		BlockPos pos = null;
		BlockState state = null;
		RandomSource random = null;
		Object key;
		Material.Baked material;

		try {
			key = probe.createGeometryKey(level, pos, state, random);
			material = probe.particleMaterial(level, pos, state);
		} catch (IncompatibleClassChangeError e) {
			throw new IllegalStateException(REFUSAL_PREFIX + "a plain BlockStateModel that overrides neither"
					+ " resolved method threw IncompatibleClassChangeError when createGeometryKey or"
					+ " particleMaterial(level,pos,state) was invoked on it. The declarations exist but do not"
					+ " resolve the pair, so EVERY model in the game would fail this way at its first call, with"
					+ " no line of this module in the trace. BlockStateModelMixin must declare them as"
					+ " default methods forwarding to FabricBlockStateModel.super.", e);
		} catch (Throwable t) {
			throw new IllegalStateException(REFUSAL_PREFIX + "calling createGeometryKey and"
					+ " particleMaterial(level,pos,state) on a plain BlockStateModel threw " + t
					+ ", so the pair is not resolved the way the module's own declarations promise", t);
		}

		System.out.println("[Forbric] fabric-renderer-api-v1 native: conflicting defaults resolved:"
				+ " BlockStateModel declares createGeometryKey(...)Object and"
				+ " particleMaterial(...)Material$Baked itself, and calling both on a plain BlockStateModel"
				+ " returned " + key + " and " + material + " rather than throwing"
				+ " IncompatibleClassChangeError");
	}

	// ------------------------------------------------------------------
	// 3. the two refusals this module's published purpose depends on
	// ------------------------------------------------------------------

	private static void verifyRendererManagerRefusals() {
		String before = RendererManager.isRendererRegistered()
				? RendererManager.activeRendererName()
				: "(none)";

		try {
			Renderer.register(null);
			throw new IllegalStateException(REFUSAL_PREFIX + "Renderer.register(null) did not throw. Upstream's"
					+ " RendererManager refuses a null plug-in with a NullPointerException naming the reason,"
					+ " and a registration that silently accepted null would leave Renderer.get() answering"
					+ " with a plug-in that cannot render anything.");
		} catch (NullPointerException expected) {
			// The refusal, driven. Nothing was assigned: the null check precedes the assignment.
		} catch (UnsupportedOperationException unexpected) {
			throw new IllegalStateException(REFUSAL_PREFIX + "Renderer.register(null) threw "
					+ "UnsupportedOperationException instead of the null refusal, so a SECOND registration is"
					+ " reported as a null one and the two failure modes are indistinguishable", unexpected);
		}

		if (!RendererManager.isRendererRegistered()) {
			try {
				Renderer.get();
				throw new IllegalStateException(REFUSAL_PREFIX + "Renderer.get() answered before any plug-in was"
						+ " registered. Upstream throws UnsupportedOperationException naming the reason, and a"
						+ " silent null would turn every FRAPI consumer's very first call into a"
						+ " NullPointerException somewhere else.");
			} catch (UnsupportedOperationException expected) {
				// The refusal, driven.
			}

			System.out.println("[Forbric] fabric-renderer-api-v1 native: RendererManager refusals driven:"
					+ " register(null) and get()-before-registration both threw, and no registration slot was"
					+ " consumed (a renderer that registers later still gets the first one)");
		} else {
			// A plug-in is already registered - which is the normal case for a real client, and means the
			// remaining refusal to drive is the "only one" one. Registering a second plug-in throws and
			// does NOT replace the first, so this is safe to drive and is the stronger direction anyway.
			try {
				Renderer.register(new NoOpRenderer());
				throw new IllegalStateException(REFUSAL_PREFIX + "a SECOND Renderer was accepted. Upstream"
						+ " refuses a second plug-in, and accepting one would silently replace whichever"
						+ " renderer the client already had - the exact silent substitution this project"
						+ " exists to prevent.");
			} catch (UnsupportedOperationException expected) {
				// The refusal, driven.
			}

			System.out.println("[Forbric] fabric-renderer-api-v1 native: RendererManager refusals driven:"
					+ " a renderer (" + before + ") was already registered, register(null) threw, and"
					+ " registering a second one threw without replacing it");
		}
	}

	/** Never registered; exists only so the "only one renderer" refusal can be driven. */
	private static final class NoOpRenderer implements Renderer {
		@Override
		public net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter quadEmitter(
				java.util.function.Consumer<? super net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView> consumer) {
			return null;
		}

		@Override
		public net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableMesh mutableMesh() {
			return null;
		}

		@Override
		public net.fabricmc.fabric.api.client.renderer.v1.render.AltModelBlockRenderer altModelBlockRenderer(
				boolean ambientOcclusion, boolean cull, net.minecraft.client.color.block.BlockColors blockColors) {
			return null;
		}
	}

	private static String loaderName(ClassLoader loader) {
		return loader == null ? "(bootstrap)" : loader.getClass().getName();
	}
}
