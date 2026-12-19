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

package net.fabricmc.fabric.impl.client.rendering.fluid;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import net.fabricmc.api.ClientModInitializer;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndLightGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderingRegistry;

/**
 * This module's host integration, and the guard that proves it took effect.
 *
 * <p>Three things this module delivers are invisible when they fail:
 * <ul>
 *   <li>the class tweaker's <b>one</b> directive -
 *       {@code transitive-accessible field FluidRenderer fluidModels} - which a mod compiled against
 *       Fabric reads directly. Forbric's discovery layer logs a class tweaker as applied whether or
 *       not the widening is on the loaded class (measured in the previous batch for an
 *       {@code inject-interface} directive), so it is asked of the loaded class here;</li>
 *   <li>{@code FluidRendererMixin}'s overlay bridge, whose premise is that the host really has a
 *       single {@code BlockState.shouldDisplayFluidOverlay} call site in {@code tesselate};</li>
 *   <li>the {@link FluidRendering.DefaultRenderer} bridge, which is a {@link ScopedValue} rather
 *       than a field - so a missing bind is not a null pointer, it is a silent fall-through to the
 *       vanilla renderer. That one is driven end to end, both directions.</li>
 * </ul>
 */
public final class NativeBootstrap implements ClientModInitializer {
	private static final String MOD = "fabric-rendering-fluids-v1";
	private static final String TOKEN = "FORBRIC-FLUID-BRIDGE-NOT-ARMED";

	private static boolean installed;

	private NativeBootstrap() {
	}

	@Override
	public void onInitializeClient() {
		install();
	}

	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println(MOD + " native: installing; classLoader=" + NativeBootstrap.class.getClassLoader());
		verifyBridgesArmed();
		printDivergences();
		System.out.println(MOD + " native: bridge guard PASSED");
		System.out.println(MOD + " native: installed");
	}

	public static void verifyBridgesArmed() {
		verifyClassTweakerArmed();
		verifyMixinAnchors();
		verifyRegistryDefaults();
		verifyDefaultRendererBridge();
	}

	// ------------------------------------------------------------------ (1) the class tweaker

	/**
	 * {@code transitive-accessible field net/minecraft/client/renderer/block/FluidRenderer fluidModels
	 * Lnet/minecraft/client/renderer/block/FluidStateModelSet;} - read off the loaded class.
	 *
	 * <p>This is not decoration. {@link FluidRenderer}'s javadoc in the published API tells a mod to
	 * use {@code fluidRenderer.fluidModels}, and a mod compiled against Fabric links against a
	 * {@code getfield} that only resolves if the field is public at runtime.
	 */
	private static void verifyClassTweakerArmed() {
		Field field;
		try {
			field = FluidRenderer.class.getDeclaredField("fluidModels");
		} catch (NoSuchFieldException e) {
			throw new IllegalStateException(TOKEN + ": the deployed FluidRenderer declares no field"
					+ " fluidModels at all, so the class tweaker widened nothing and the published API's"
					+ " documented access path is gone.", e);
		}

		if (!Modifier.isPublic(field.getModifiers())) {
			throw new IllegalStateException(TOKEN + ": FluidRenderer.fluidModels is "
					+ Modifier.toString(field.getModifiers()) + ", not public, on the LOADED class."
					+ " The module's own classtweaker declares"
					+ " 'transitive-accessible field net/minecraft/client/renderer/block/FluidRenderer"
					+ " fluidModels Lnet/minecraft/client/renderer/block/FluidStateModelSet;' and the"
					+ " discovery layer reports class tweakers as applied whether or not they are - so a"
					+ " mod that reads fluidModels would fail with IllegalAccessError and nothing would"
					+ " have said so.");
		}
	}

	// ------------------------------------------------------------------ (2) the mixin anchors

	private static void verifyMixinAnchors() {
		// FluidRendererMixin's HEAD injector and its @WrapOperation both name this method, with the
		// parameter table taken from javap -p -s rather than counted by hand.
		expectMethod(FluidRenderer.class, "tesselate", BlockAndTintGetter.class, BlockPos.class,
				FluidRenderer.Output.class, BlockState.class, FluidState.class);

		// The wrap's call-site target. If this is renamed the injector is fatal on its own
		// (injectors.defaultRequire = 1); the check is here so the failure names the call site rather
		// than only the mixin. NOTE the parameter type: the deployed call passes
		// net.minecraft.world.level.BlockAndLightGetter, which is NOT the
		// client.renderer.block.BlockAndTintGetter that tesselate's own signature names.
		expectMethod(BlockState.class, "shouldDisplayFluidOverlay", BlockAndLightGetter.class,
				BlockPos.class, FluidState.class);

		// FluidStateModelSetMixin's @WrapMethod target.
		try {
			Method bake = FluidStateModelSet.class.getDeclaredMethod("bake",
					net.minecraft.client.resources.model.sprite.MaterialBaker.class);

			if (!Modifier.isStatic(bake.getModifiers())) {
				throw new IllegalStateException(TOKEN + ": FluidStateModelSet.bake is not static, so the"
						+ " @WrapMethod handler cannot carry the Operation the host's caller passes.");
			}

			if (bake.getReturnType() != Map.class) {
				throw new IllegalStateException(TOKEN + ": FluidStateModelSet.bake returns "
						+ bake.getReturnType().getName() + ", not java.util.Map, so the baked-model"
						+ " splice would be against the wrong type.");
			}
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": FluidStateModelSet.bake(MaterialBaker) is gone,"
					+ " so a mod's registered FluidModel.Unbaked could never be baked and custom fluid"
					+ " models would silently keep the missing model.", e);
		}
	}

	// ------------------------------------------------------------------ (3) the registry's answers

	/**
	 * Both directions, on real blocks: the default must be Fabric's own clause, and an explicit
	 * registration must override it. An always-true registry would be as wrong as an always-false one.
	 */
	private static void verifyRegistryDefaults() {
		Block notTransparent = net.minecraft.world.level.block.Blocks.STONE;
		Block transparent = net.minecraft.world.level.block.Blocks.GLASS;
		Block leaves = net.minecraft.world.level.block.Blocks.OAK_LEAVES;

		if (FluidRenderingRegistry.isBlockTransparent(notTransparent)) {
			throw new IllegalStateException(TOKEN + ": isBlockTransparent(stone) returned true. Fabric's"
					+ " default is 'block instanceof HalfTransparentBlock || block instanceof"
					+ " LeavesBlock', measured with javap -p -c to be the same clause the deployed"
					+ " host's Block.shouldDisplayFluidOverlay carries.");
		}

		if (!FluidRenderingRegistry.isBlockTransparent(transparent)
				|| !(transparent instanceof net.minecraft.world.level.block.HalfTransparentBlock)) {
			throw new IllegalStateException(TOKEN + ": glass is not reported transparent, or is no"
					+ " longer a HalfTransparentBlock - either way the default clause of"
					+ " isBlockTransparent no longer matches the block it is documented against.");
		}

		if (!(leaves instanceof LeavesBlock) || !FluidRenderingRegistry.isBlockTransparent(leaves)) {
			throw new IllegalStateException(TOKEN + ": leaves are not reported transparent, so the"
					+ " second half of the default clause is gone.");
		}

		// The override, and its removal - the registry is the module's own state, so an entry added
		// here must be visible and a block with no entry must not be. STONE is used so nothing else
		// in the game observes the change before it is reverted.
		FluidRenderingRegistry.setBlockTransparency(notTransparent, true);

		try {
			if (!FluidRenderingRegistryImpl.hasTransparencyOverride(notTransparent)) {
				throw new IllegalStateException(TOKEN + ": setBlockTransparency(stone, true) registered"
						+ " nothing, so a Fabric mod's overlay override can never reach the wrap that"
						+ " consults it.");
			}

			if (!FluidRenderingRegistry.isBlockTransparent(notTransparent)) {
				throw new IllegalStateException(TOKEN + ": setBlockTransparency(stone, true) did not"
						+ " change isBlockTransparent(stone).");
			}
		} finally {
			FluidRenderingRegistry.setBlockTransparency(notTransparent, false);
			FluidRenderingRegistry.setBlockTransparency(notTransparent, false);
		}

		// The never-null contract, which upstream's javadoc and Sodium both rely on:
		// FluidRenderingRegistry.get is documented to return a handler for any fluid, and Sodium calls
		// it before deciding whether an override exists.
		FluidRenderHandler any = FluidRenderingRegistry.get(net.minecraft.world.level.material.Fluids.WATER);

		if (any == null) {
			throw new IllegalStateException(TOKEN + ": FluidRenderingRegistry.get(water) returned null."
					+ " Upstream returns a shared no-op handler, never null; a null here silently"
					+ " disables the whole FluidRenderHandler path for vanilla fluids.");
		}
	}

	// ------------------------------------------------------------------ (4) the DefaultRenderer bridge

	/**
	 * {@link FluidRendering.DefaultRenderer} is carried in a {@link ScopedValue}, so the failure mode
	 * of a missing bind is not an exception - it is a silent fall-through to the vanilla renderer.
	 * Both directions are driven, and neither touches Minecraft: the renderer passed in is a
	 * recording lambda, and the fluid renderer instance is null because the default path is exactly
	 * what must NOT run here.
	 */
	private static void verifyDefaultRendererBridge() {
		AtomicBoolean reached = new AtomicBoolean();

		// NOT a lambda: FluidRendering.DefaultRenderer declares no abstract method at all - its one
		// member is `default`. A lambda over it does not compile, which is itself worth recording,
		// because the same shape means a mod cannot accidentally pass a wrong-shaped lambda either.
		FluidRendering.DefaultRenderer recording = new FluidRendering.DefaultRenderer() {
			@Override
			public void render(FluidRenderer fluidRenderer, FluidRenderHandler handler,
					BlockAndTintGetter level, BlockPos pos, FluidRenderer.Output output,
					BlockState blockState, FluidState fluidState) {
				reached.set(true);
			}
		};

		FluidRenderHandler asksForDefault = new FluidRenderHandler() {
			@Override
			public void renderFluid(FluidRenderer fluidRenderer, BlockPos pos, BlockAndTintGetter level,
					FluidRenderer.Output output, BlockState blockState, FluidState fluidState) {
				// This is what a Fabric mod writes to render "the default geometry", and it is the
				// only path that reaches DefaultRenderer.
				FluidRenderHandler.super.renderFluid(fluidRenderer, pos, level, output, blockState, fluidState);
			}
		};

		FluidRendering.render(null, asksForDefault, null, null, null, null, null, recording);

		if (!reached.get()) {
			throw new IllegalStateException(TOKEN + ": FluidRendering.render(...) with a"
					+ " DefaultRenderer supplied did NOT reach it when the handler asked for the"
					+ " default geometry. The ScopedValue bind is the whole mechanism: with it absent,"
					+ " FluidRenderHandler.super.renderFluid falls through to the vanilla renderer"
					+ " instead and a mod's custom fluid geometry is drawn twice - or not at all - with"
					+ " nothing logged.");
		}

		reached.set(false);

		// The other direction: a handler that renders its own geometry must NOT be diverted.
		FluidRenderHandler drawsItsOwn = new FluidRenderHandler() {
			@Override
			public void renderFluid(FluidRenderer fluidRenderer, BlockPos pos, BlockAndTintGetter level,
					FluidRenderer.Output output, BlockState blockState, FluidState fluidState) {
				// deliberately does not call super
			}
		};

		FluidRendering.render(null, drawsItsOwn, null, null, null, null, null, recording);

		if (reached.get()) {
			throw new IllegalStateException(TOKEN + ": FluidRendering.render(...) reached the"
					+ " DefaultRenderer even though the handler never asked for default geometry.");
		}

		// And the ScopedValue must be unbound once the call returns, or the NEXT render on this
		// thread would silently take the wrong branch.
		if (FluidRenderingImpl.IS_RENDERING_VANILLA_DEFAULT.isBound()) {
			throw new IllegalStateException(TOKEN + ": IS_RENDERING_VANILLA_DEFAULT is still bound"
					+ " after FluidRendering.render returned. ScopedValue unbinds on exit; a binding"
					+ " that outlives the call would make tesselate skip the whole handler path for"
					+ " every later fluid.");
		}
	}

	// ------------------------------------------------------------------ divergences

	private static void printDivergences() {
		System.out.println("NATIVE-DIVERGENCE " + MOD + " fluid-overlay-host-block-override:"
				+ " the overlay decision is taken from the host's BlockState.shouldDisplayFluidOverlay,"
				+ " whose default clause is byte-identical to Fabric's, so a block nobody registered"
				+ " gets the same answer on both loaders. A block that OVERRIDES"
				+ " shouldDisplayFluidOverlay for itself (a NeoForge facility with no Fabric analogue)"
				+ " keeps its own answer here, where Fabric would replace it with"
				+ " 'instanceof HalfTransparentBlock || instanceof LeavesBlock'.");
		System.out.println("NATIVE-DIVERGENCE " + MOD + " fluid-models-splice-order:"
				+ " FluidStateModelSet.bake is wrapped, so this module's registered"
				+ " FluidModel.Unbaked entries are spliced into the map AFTER the host's own"
				+ " ClientHooks.gatherFluidModels has run. Where a NeoForge mod and a Fabric mod register"
				+ " a model for the same Fluid, the Fabric registration wins here; on Fabric only the"
				+ " Fabric one exists.");
		System.out.println(MOD + " native: runtime divergences reported: 2");
	}

	// ------------------------------------------------------------------ helpers

	private static void expectMethod(Class<?> owner, String name, Class<?>... params) {
		try {
			owner.getMethod(name, params);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " does not exist with the descriptor this module's mixin names, so that injector"
					+ " cannot resolve.", e);
		}
	}
}
