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

package net.fabricmc.fabric.impl.block;

import net.fabricmc.api.ModInitializer;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.block.v1.FabricBlock;
import net.fabricmc.fabric.api.block.v1.FabricBlockState;

/**
 * This module's host integration, and the guard that proves it actually took effect.
 *
 * <p>The module publishes no event and fires nothing - its whole surface is three interfaces that a
 * class tweaker injects and two concrete declarations that resolve a default-method collision. Every
 * one of those five things can fail <b>silently</b> on this host:
 *
 * <ul>
 *   <li>A {@code transitive-inject-interface} directive is logged as applied by the discovery layer
 *       whether or not it stuck - the platform has already measured one interface that was logged
 *       as applied and was absent on the loaded class. If {@code Block += FabricBlock} did not stick,
 *       a mod's {@code (FabricBlock) block} is a {@link ClassCastException}, and
 *       {@code FabricBlockState.getAppearance} fails one level further down inside
 *       {@code BlockState.getBlock().getAppearance(...)}.</li>
 *   <li>If {@code BlockMixin} or {@code BlockStateMixin} does not apply, <b>nothing throws</b>: the
 *       two NeoForge defaults still answer. For {@code getAppearance} they happen to answer the same
 *       thing today (measured, see each mixin's javadoc), which is exactly why the failure has to be
 *       detected by <b>declaration</b> and not by value - a value check would pass either way and
 *       would then pass forever, including after a host change that made the two defaults
 *       disagree.</li>
 *   <li>{@code BlockBehaviourPropertiesMixin} is the only implementation of
 *       {@code FabricBlock.FabricProperties.blockId()} anywhere. Upstream's interface default throws
 *       {@code AssertionError("Implemented in Mixin")}, so if the mixin is missing, every mod that
 *       reads a block's id from its {@code Properties} gets an {@code AssertionError} - or, for
 *       {@code blockIdOrThrow()}, an {@code AssertionError} instead of the documented
 *       {@code NullPointerException}.</li>
 * </ul>
 *
 * <p>So the guard asks the <b>loaded</b> classes, and it asks in both directions where an answer is
 * observable without a world: {@code Blocks.AIR} is a real {@link Block} with a real
 * {@link BlockState}, and {@code BlockBehaviour.Properties} is constructible.
 */
public final class NativeBootstrap implements ModInitializer {
	private static final String MOD = "fabric-block-api-v1";
	private static final String TOKEN = "FORBRIC-BLOCKAPI-BRIDGE-NOT-ARMED";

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

	/** Every assertion here is one whose violation is silent on this host. */
	public static void verifyBridgesArmed() {
		// (1) The class tweaker's three inject-interface directives, read off the LOADED classes.
		assertInjected(Block.class, FabricBlock.class,
				"transitive-inject-interface net/minecraft/world/level/block/Block"
						+ " net/fabricmc/fabric/api/block/v1/FabricBlock",
				"a mod's '(FabricBlock) block' is a ClassCastException and FabricBlock.getAppearance"
						+ " is unreachable, so no block can publish an appearance");

		assertInjected(BlockBehaviour.Properties.class, FabricBlock.FabricProperties.class,
				"transitive-inject-interface net/minecraft/world/level/block/state/BlockBehaviour$Properties"
						+ " net/fabricmc/fabric/api/block/v1/FabricBlock$FabricProperties",
				"FabricBlock.FabricProperties.blockId() and blockIdOrThrow() are unreachable, so no mod"
						+ " can read a block's id from its Properties");

		assertInjected(BlockState.class, FabricBlockState.class,
				"transitive-inject-interface net/minecraft/world/level/block/state/BlockState"
						+ " net/fabricmc/fabric/api/block/v1/FabricBlockState",
				"a mod's '(FabricBlockState) state' is a ClassCastException and"
						+ " FabricBlockState.getAppearance is unreachable, so connected-texture models"
						+ " cannot query an appearance through a BlockState at all");

		// (2) The two collision resolutions must be DECLARED BY THE TARGET CLASS. Checked by
		//     declaration and not by value: today NeoForge's two defaults return the same answer as
		//     Fabric's, so a value check would pass with these mixins absent - and would keep passing
		//     until the day the two answers differ, which is the day it would matter. This is the
		//     assertion that a dropped BlockMixin or BlockStateMixin fails, and it fails in BOTH
		//     directions: the class must be the declaring class, and the method must be there at all.
		assertDeclaredBy(Block.class, "getAppearance",
				"BlockState.getAppearance delegates straight into Block.getAppearance, so the two"
						+ " maximally-specific defaults (FabricBlock's and IBlockExtension's) are"
						+ " unresolved and the first appearance query throws IncompatibleClassChangeError",
				BlockState.class, net.minecraft.world.level.BlockAndLightGetter.class,
				net.minecraft.core.BlockPos.class, net.minecraft.core.Direction.class,
				BlockState.class, net.minecraft.core.BlockPos.class);

		assertDeclaredBy(BlockState.class, "getAppearance",
				"FabricBlockState.getAppearance resolves to two maximally-specific defaults"
						+ " (FabricBlockState's and IBlockStateExtension's) and the first call throws"
						+ " IncompatibleClassChangeError",
				net.minecraft.world.level.BlockAndLightGetter.class, net.minecraft.core.BlockPos.class,
				net.minecraft.core.Direction.class, BlockState.class, net.minecraft.core.BlockPos.class);

		// (3) The answers, on a real block, in both directions and through both interfaces. AIR is
		//     the one block whose every answer is knowable without a world: its default state, and an
		//     appearance query that must come back as the state it was handed (FabricBlock's default,
		//     which is also NeoForge's - so this half checks that the CHAIN is intact, and the
		//     declaration check above is what checks that Fabric's declaration is the one in it).
		Block air = Blocks.AIR;
		BlockState airState = air.defaultBlockState();
		BlockState sentinel = Blocks.STONE.defaultBlockState();
		BlockState appearance = ((FabricBlockState) airState)
				.getAppearance(null, net.minecraft.core.BlockPos.ZERO, net.minecraft.core.Direction.UP,
						sentinel, net.minecraft.core.BlockPos.ZERO);

		if (appearance != airState) {
			throw new IllegalStateException(TOKEN + ": FabricBlockState.getAppearance on"
					+ " minecraft:air returned " + appearance + " instead of its own state " + airState
					+ ". AIR does not override getAppearance, so the chain"
					+ " BlockState.getAppearance -> FabricBlockState default -> Block.getAppearance ->"
					+ " FabricBlock default must return the state it was called with. A different"
					+ " answer means one of the two declarations forwards somewhere else.");
		}

		// Provided enchantment power: the one Fabric member that is NOT a collision. Its default is
		// 1.0f, and AIR is not in ENCHANTMENT_POWER_PROVIDER, so the contract answer for AIR is still
		// the default 1.0f - the tag gate lives in the mixin that consumes it, not in the getter.
		float power = ((FabricBlockState) airState)
				.getProvidedEnchantmentPower(null, net.minecraft.core.BlockPos.ZERO);

		if (power != 1.0f) {
			throw new IllegalStateException(TOKEN + ": FabricBlock.getProvidedEnchantmentPower's"
					+ " default is 1.0f and minecraft:air does not override it, but the loaded chain"
					+ " answered " + power + ". fabric-block-api-v1's enchantment-power hop is then"
					+ " either absent or reading a different member.");
		}

		// (4) The properties half, whose failure IS loud but the wrong kind of loud: upstream's
		//     interface default throws AssertionError("Implemented in Mixin"), which is what a mod
		//     would see instead of its block id.
		BlockBehaviour.Properties properties = BlockBehaviour.Properties.of();
		ResourceKey<Block> unset = ((FabricBlock.FabricProperties) properties).blockId();

		if (unset != null) {
			throw new IllegalStateException(TOKEN + ": FabricBlock.FabricProperties.blockId() on a"
					+ " fresh BlockBehaviour.Properties returned " + unset + " instead of null."
					+ " BlockBehaviourPropertiesMixin must NOT apply if the field is already set, so"
					+ " either the mixin is wrong or the host now pre-populates the id.");
		}

		boolean threwNullPointer = false;
		try {
			((FabricBlock.FabricProperties) properties).blockIdOrThrow();
		} catch (NullPointerException expected) {
			threwNullPointer = true;
		} catch (Throwable other) {
			throw new IllegalStateException(TOKEN + ": FabricBlock.FabricProperties.blockIdOrThrow() on"
					+ " a Properties with no id threw " + other + " instead of the documented"
					+ " NullPointerException; BlockBehaviourPropertiesMixin is missing and the interface"
					+ " default's AssertionError(\"Implemented in Mixin\") is what a mod would see.", other);
		}

		if (!threwNullPointer) {
			throw new IllegalStateException(TOKEN + ": FabricBlock.FabricProperties.blockIdOrThrow() on"
					+ " a Properties with no id did not throw, and Fabric's published contract says it"
					+ " throws NullPointerException when the id is not set.");
		}

		// The positive half: setId(id) then blockId() must return that very key. Compared field by
		// field rather than by identity, because the key this module can construct is not the key the
		// mixin returns unless both came from the same class loader - and comparing two ResourceKey
		// handles across class loaders is the exact mistake that makes a check compare a thing with
		// itself. Resources are compared by their own name instead, which is what a mod reads.
		ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK,
				Identifier.fromNamespaceAndPath("forbric_block_api_v1_guard", "probe"));
		BlockBehaviour.Properties keyed = BlockBehaviour.Properties.of().setId(key);
		Object read = ((FabricBlock.FabricProperties) keyed).blockId();

		if (read == null) {
			throw new IllegalStateException(TOKEN + ": FabricBlock.FabricProperties.blockId() returned"
					+ " null after BlockBehaviour.Properties.setId(" + key + ");"
					+ " BlockBehaviourPropertiesMixin's @Shadow field does not see the field the host"
					+ " writes, so no mod can read the id it just set.");
		}

		// ResourceKey's own toString is "ResourceKey[<registry> / <identifier>]", which is exactly the
		// pair a mod would read, and it renders identically whichever class loader the key came from.
		String expected = String.valueOf(key);
		String actual = String.valueOf(read);

		if (!expected.equals(actual)) {
			throw new IllegalStateException(TOKEN + ": FabricBlock.FabricProperties.blockId() after"
					+ " setId(" + expected + ") returned " + actual + "."
					+ " The @Shadow field is reading a different field than setId writes.");
		}
	}

	private static void assertInjected(Class<?> target, Class<?> injected, String directive,
			String consequence) {
		if (!injected.isAssignableFrom(target)) {
			throw new IllegalStateException(TOKEN + ": the class tweaker's '" + directive + "' did not"
					+ " take effect on the loaded " + target.getName() + " (" + injected.getName()
					+ ".isAssignableFrom(" + target.getName() + ") is false), so " + consequence + ".");
		}
	}

	private static void assertDeclaredBy(Class<?> owner, String name, String consequence,
			Class<?>... parameters) {
		java.lang.reflect.Method method;

		try {
			method = owner.getMethod(name, parameters);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " does not exist on the loaded class at all; " + consequence, e);
		}

		if (method.getDeclaringClass() != owner) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " resolves to " + method.getDeclaringClass().getName() + " instead of being"
					+ " declared by " + owner.getName() + ", so the mixin that resolves the collision"
					+ " did not apply: " + consequence + ".");
		}
	}
}
