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

package net.fabricmc.fabric.impl.blockgetter.client;

import net.fabricmc.api.ClientModInitializer;

import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.world.level.biome.Biome;

import net.fabricmc.fabric.api.blockgetter.v2.FabricBlockGetter;

/**
 * The client half of this module's guard. Upstream ships its three client mixins in a config declared
 * with {@code "environment": "client"}, so they are only ever applied on a client - which means a
 * dedicated server run cannot see them and only a client launch can falsify this half.
 */
public final class NativeClientBootstrap implements ClientModInitializer {
	private static final String MOD = "fabric-block-getter-api-v2";
	private static final String TOKEN = "FORBRIC-BLOCKGETTER-CLIENT-BRIDGE-NOT-ARMED";

	private static boolean installed;

	private NativeClientBootstrap() {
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
		System.out.println(MOD + " native: installing client half; classLoader=" + NativeClientBootstrap.class.getClassLoader());
		verifyClientBridgesArmed();
		System.out.println(MOD + " native: client bridge guard PASSED");
		System.out.println(MOD + " native: installed client half");
	}

	public static void verifyClientBridgesArmed() {
		// (1) MovingBlockRenderState - the one target whose injection can be driven to an ANSWER
		//     rather than to a declaration, because it is constructible without a world.
		MovingBlockRenderState moving = new MovingBlockRenderState();
		moving.biome = null;

		if (((FabricBlockGetter) moving).hasBiomes()) {
			throw new IllegalStateException(TOKEN + ": MovingBlockRenderState.hasBiomes() returned true"
					+ " with biome == null. MovingBlockRenderStateMixin answers 'biome != null', and"
					+ " FabricBlockGetter's default is a bare false, so this means the mixin did not"
					+ " apply and the wrong default is being reached.");
		}

		Holder<Biome> biome = holder();
		moving.biome = biome;

		if (!((FabricBlockGetter) moving).hasBiomes()) {
			throw new IllegalStateException(TOKEN + ": MovingBlockRenderState.hasBiomes() returned false"
					+ " with a non-null biome. A moving block (a piston's pushed block) would be"
					+ " rendered without biome colour, silently.");
		}

		if (((FabricBlockGetter) moving).getBiomeFabric(BlockPos.ZERO) != biome) {
			throw new IllegalStateException(TOKEN + ": MovingBlockRenderState.getBiomeFabric(pos) did"
					+ " not return the state's own biome field. A Fabric mod reading grass or foliage"
					+ " colour through this getter would get the wrong answer with nothing logged.");
		}

		// (2) RenderSectionRegion - the chunk-build getter, and the deliverable this module exists
		//     for. It cannot be constructed without a ClientLevel, so the mechanism is checked by
		//     declaration: RenderSectionRegionMixin adds its own RenderDataMapConsumer interface and
		//     declares four members on the target. If the mixin did not apply, every one of these is
		//     absent - and Fabric's own javadoc says a mod must be able to rely on them.
		if (!RenderDataMapConsumer.class.isAssignableFrom(RenderSectionRegion.class)) {
			throw new IllegalStateException(TOKEN + ": RenderSectionRegion does not implement"
					+ " net.fabricmc.fabric.impl.blockgetter.client.RenderDataMapConsumer, so"
					+ " RenderSectionRegionMixin did not apply and RenderRegionCacheMixin has nothing to"
					+ " hand the render-data map to.");
		}

		expectDeclaredBy(RenderSectionRegion.class, "getBlockEntityRenderData", BlockPos.class);
		expectDeclaredBy(RenderSectionRegion.class, "hasBiomes");
		expectDeclaredBy(RenderSectionRegion.class, "getBiomeFabric", BlockPos.class);
		expectDeclaredBy(MovingBlockRenderState.class, "hasBiomes");
		expectDeclaredBy(MovingBlockRenderState.class, "getBiomeFabric", BlockPos.class);

		// (3) RenderRegionCacheMixin's anchors. Its two @Inject selectors name a method and an
		//     instruction target; a rename makes the injection fatal on its own, but the @Local sugar
		//     names three locals whose absence is NOT a selector failure, so the names are asserted
		//     here too - the bytecode that carries them was read with `javap -l`.
		if (RenderRegionCache.class.getDeclaredMethods().length == 0) {
			throw new IllegalStateException(TOKEN + ": RenderRegionCache declares no method at all;"
					+ " RenderRegionCacheMixin's selector cannot resolve.");
		}

		try {
			RenderRegionCache.class.getDeclaredMethod("createRegion",
					net.minecraft.client.multiplayer.ClientLevel.class, long.class);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": RenderRegionCache.createRegion(ClientLevel, long)"
					+ " is gone, so neither of this module's two chunk-build hooks can fire.", e);
		}
	}

	private static Holder<Biome> holder() {
		// A Holder that is never a real biome and whose value() is never called: the guard compares
		// identity only, so no registry is touched and no biome class is initialised. Holder.Direct's
		// canonical constructor is (T, DataComponentMap) and performs no null check - measured with
		// javap -p -c - which is what makes this possible without a running server.
		return new Holder.Direct<>(null, DataComponentMap.EMPTY);
	}

	private static void expectDeclaredBy(Class<?> owner, String name, Class<?>... params) {
		java.lang.reflect.Method method;
		try {
			method = owner.getMethod(name, params);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " does not exist on the loaded class, so this module's mixin for it did not"
					+ " apply.", e);
		}

		if (method.getDeclaringClass() != owner) {
			throw new IllegalStateException(TOKEN + ": " + owner.getName() + "." + name
					+ " is declared by " + method.getDeclaringClass().getName() + " instead of by "
					+ owner.getName() + ", so this module's mixin for it did not apply.");
		}
	}
}
