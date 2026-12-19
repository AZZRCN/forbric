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

package net.fabricmc.fabric.impl.blockgetter;

import net.fabricmc.api.ModInitializer;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.entity.BlockEntity;

import net.fabricmc.fabric.api.blockgetter.v2.FabricBlockGetter;
import net.fabricmc.fabric.api.blockgetter.v2.RenderDataBlockEntity;

/**
 * This module's host integration, and the guard that proves it actually took effect.
 *
 * <p><b>Why a guard at all, for a module this small.</b> Everything this module delivers is delivered
 * by a mechanism that reports success without being observable:
 *
 * <ul>
 *   <li>the class tweaker's two {@code transitive-inject-interface} directives, which Forbric logs as
 *       applied - and which the previous batch measured <b>logged but absent on the loaded class</b>
 *       for one interface in another module;</li>
 *   <li>three mixins that declare <b>interface defaults</b>. If {@code LevelReaderMixin} does not
 *       apply, {@code LevelReader.hasBiomes()} still resolves - to {@link FabricBlockGetter}'s
 *       default, which returns {@code false} - and {@code getBiomeFabric(pos)} returns {@code null}.
 *       Nothing throws. Every mod that reads a biome through a chunk-build getter silently gets
 *       "there are no biomes here".</li>
 * </ul>
 *
 * <p>So the guard checks the two things a log line cannot: that the injected interfaces are present
 * on the <b>loaded</b> classes, and that the answers are the ones Fabric's contract promises.
 */
public final class NativeBootstrap implements ModInitializer {
	private static final String MOD = "fabric-block-getter-api-v2";
	private static final String TOKEN = "FORBRIC-BLOCKGETTER-BRIDGE-NOT-ARMED";

	private static boolean installed;

	private NativeBootstrap() {
	}

	@Override
	public void onInitialize() {
		install();
	}

	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;
		System.out.println(MOD + " native: installing; classLoader=" + NativeBootstrap.class.getClassLoader());
		verifyBridgesArmed();
		System.out.println(MOD + " native: bridge guard PASSED");
		System.out.println("NATIVE-DIVERGENCE " + MOD + " (none)");
		System.out.println(MOD + " native: installed");
	}

	/**
	 * Every assertion here is one whose violation is silent on this host, and each names the
	 * mechanism it measures so a failure cannot be read as "something, somewhere".
	 */
	public static void verifyBridgesArmed() {
		// (1) The class tweaker's two inject-interface directives, read off the LOADED classes.
		//     A directive that was logged as applied and did not stick is indistinguishable from one
		//     that did, unless somebody asks the loaded class - which is what this is.
		if (!FabricBlockGetter.class.isAssignableFrom(BlockGetter.class)) {
			throw new IllegalStateException(TOKEN + ": the class tweaker's"
					+ " 'transitive-inject-interface net/minecraft/world/level/BlockGetter"
					+ " net/fabricmc/fabric/api/blockgetter/v2/FabricBlockGetter' did not take effect on"
					+ " the loaded BlockGetter."
					+ " A mod's '(FabricBlockGetter) blockGetter' is then a ClassCastException, and"
					+ " getBlockEntityRenderData() - the only thread-safe way to read a block entity"
					+ " during chunk building - is unreachable.");
		}

		if (!RenderDataBlockEntity.class.isAssignableFrom(BlockEntity.class)) {
			throw new IllegalStateException(TOKEN + ": the class tweaker's"
					+ " 'transitive-inject-interface net/minecraft/world/level/block/entity/BlockEntity"
					+ " net/fabricmc/fabric/api/blockgetter/v2/RenderDataBlockEntity' did not take effect"
					+ " on the loaded BlockEntity, so BlockEntityMixin cannot supply getRenderData() and"
					+ " no block entity can publish render data at all.");
		}

		// (2) The values, not just the shape. EmptyBlockGetter is a real BlockGetter with no block
		//     entity at any position and no biome source, so both defaults are observable without a
		//     world: the first must be Fabric's null, the second must be Fabric's false.
		BlockGetter empty = EmptyBlockGetter.INSTANCE;
		Object renderData = ((FabricBlockGetter) empty).getBlockEntityRenderData(BlockPos.ZERO);

		if (renderData != null) {
			throw new IllegalStateException(TOKEN + ": FabricBlockGetter.getBlockEntityRenderData on a"
					+ " BlockGetter with no block entity returned " + renderData + " instead of null."
					+ " The method must reach BlockEntity.getRenderData() through the injected"
					+ " interface, and a non-null answer here means it is not.");
		}

		if (((FabricBlockGetter) empty).hasBiomes()) {
			throw new IllegalStateException(TOKEN + ": FabricBlockGetter.hasBiomes() on a BlockGetter"
					+ " that is not a LevelReader returned true. The default is false and only"
					+ " LevelReaderMixin may change it, so this means the wrong default is being"
					+ " reached - or that a class which is not a biome source is claiming to be one.");
		}

		// (3) The mixin that carries the whole point of the module. LevelReaderMixin re-declares
		//     hasBiomes() and getBiomeFabric() CONCRETELY on LevelReader; if it is missing, both
		//     resolve to FabricBlockGetter's defaults instead and the declaring class says so. This
		//     is checked by declaration rather than by value because a LevelReader cannot be
		//     instantiated without a world, and the failure it catches is exactly the silent one:
		//     a LevelReader that answers "no biomes" and a null biome.
		assertDeclaredBy(LevelReader.class, "hasBiomes",
				"an unmodified FabricBlockGetter default returns false, so every LevelReader in the"
				+ " game would silently report that biome retrieval is unsupported");
		assertDeclaredBy(LevelReader.class, "getBiomeFabric",
				"an unmodified FabricBlockGetter default returns null, so every mod reading a biome"
				+ " through a chunk-build getter would silently get no biome");
	}

	private static void assertDeclaredBy(Class<?> owner, String name, String consequence) {
		java.lang.reflect.Method method;
		try {
			method = name.equals("getBiomeFabric")
					? owner.getMethod(name, BlockPos.class)
					: owner.getMethod(name);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " does not exist on the loaded class at all; " + consequence, e);
		}

		if (method.getDeclaringClass() != owner) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " is declared by " + method.getDeclaringClass().getName() + " instead of by "
					+ owner.getName() + ", so net.fabricmc.fabric.mixin.blockgetter.LevelReaderMixin did"
					+ " not apply: " + consequence + ".");
		}
	}
}
