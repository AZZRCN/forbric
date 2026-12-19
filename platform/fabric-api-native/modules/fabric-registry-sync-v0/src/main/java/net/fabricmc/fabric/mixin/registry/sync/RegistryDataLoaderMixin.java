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

package net.fabricmc.fabric.mixin.registry.sync;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryLoadTask;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;

import net.fabricmc.fabric.api.event.registry.DynamicRegistrySetupCallback;
import net.fabricmc.fabric.impl.registry.sync.DynamicRegistryViewImpl;

/**
 * Implements {@link DynamicRegistrySetupCallback}, and tells the reload path whether it is loading a
 * server's registries or a client's.
 *
 * <h2>Two injectors retargeted one layer up, and why that is not an approximation</h2>
 *
 * <p>Upstream anchors on the private
 * {@code RegistryDataLoader.load(LoaderFactory, List, List, Executor)} and on its call inside the
 * four-argument {@code load(ResourceManager, List, List, Executor)}. Both moved on this host, and the
 * measurement is in {@code javap -p -c} of the deployed
 * {@code minecraft-patched-26.2.0.88.jar}:
 *
 * <ul>
 *   <li>The four-argument method is now a <b>three-instruction forwarder</b> into the five-argument
 *       {@code load(ResourceManager, List, List, Executor, List)} with {@code List.of()} for the
 *       pending tags, so it no longer contains the call upstream anchors on. The call into the real
 *       loader now lives in the five-argument method, with {@code iconst_1} for the {@code isServer}
 *       flag — which is exactly the fact upstream's {@code ScopedValue.where(IS_SERVER, true)} was
 *       synthesising. Same concept, same moment, one overload up.</li>
 *   <li>The private loader gained a trailing {@code boolean}: it is
 *       {@code load(LoaderFactory, List, List, Executor, boolean)}. The
 *       {@code CompletableFuture.supplyAsync(Supplier, Executor)} call upstream wraps is still inside
 *       it, at offset 12, with the same arguments. Only the enclosing descriptor changed, so the
 *       handler signature is upstream's unchanged and only the {@code method} string is retargeted.</li>
 * </ul>
 *
 * <p><b>Both retargets carry {@code require = 1} implicitly</b> (the config sets
 * {@code injectors.defaultRequire = 1}), so if a future host moves either call site the launch fails
 * by name instead of leaving the server flag unset — which would show up as client-side dynamic
 * registries being reported to {@code DynamicRegistrySetupCallback}, or not, silently.
 */
@Mixin(RegistryDataLoader.class)
public class RegistryDataLoaderMixin {
	@Unique
	private static final ScopedValue<Boolean> IS_SERVER = ScopedValue.newInstance();

	@WrapOperation(method = "load(Lnet/minecraft/server/packs/resources/ResourceManager;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Ljava/util/List;)Ljava/util/concurrent/CompletableFuture;", at = @At(value = "INVOKE", target = "Lnet/minecraft/resources/RegistryDataLoader;load(Lnet/minecraft/resources/RegistryDataLoader$LoaderFactory;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Z)Ljava/util/concurrent/CompletableFuture;"))
	private static CompletableFuture<RegistryAccess.Frozen> wrapIsServerCall(@Coerce Object loaderFactory, List<HolderLookup.RegistryLookup<?>> contextRegistries, List<RegistryDataLoader.RegistryData<?>> registriesToLoad, Executor executor, boolean isServer, Operation<CompletableFuture<RegistryAccess.Frozen>> original) {
		return ScopedValue.where(IS_SERVER, true).call(() -> original.call(loaderFactory, contextRegistries, registriesToLoad, executor, isServer));
	}

	@ModifyArg(method = "load(Lnet/minecraft/resources/RegistryDataLoader$LoaderFactory;Ljava/util/List;Ljava/util/List;Ljava/util/concurrent/Executor;Z)Ljava/util/concurrent/CompletableFuture;", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
	private static Supplier<CompletableFuture<RegistryAccess.Frozen>> supplyAsync(Supplier<CompletableFuture<RegistryAccess.Frozen>> supplier) {
		final boolean isServer = IS_SERVER.orElse(false);
		return () -> ScopedValue.where(IS_SERVER, isServer).call(supplier::get);
	}

	@ModifyArg(method = "lambda$load$0", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
	private static Function<Void, RegistryAccess.Frozen> thenApplyAsync(Function<Void, RegistryAccess.Frozen> function) {
		final boolean isServer = IS_SERVER.get();
		return (arg1) -> ScopedValue.where(IS_SERVER, isServer).call(() -> function.apply(arg1));
	}

	@WrapOperation(
			method = "lambda$load$0",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/resources/RegistryDataLoader;createContext(Ljava/util/List;Ljava/util/List;)Lnet/minecraft/resources/RegistryOps$RegistryInfoLookup;")
	)
	private static RegistryOps.RegistryInfoLookup beforeLoad(List<HolderLookup.RegistryLookup<?>> contextRegistries, List<RegistryLoadTask<?>> loadTasks, Operation<RegistryOps.RegistryInfoLookup> original) {
		if (IS_SERVER.get()) {
			Map<ResourceKey<? extends Registry<?>>, Registry<?>> registries = new IdentityHashMap<>(loadTasks.size());

			for (RegistryLoadTask<?> entry : loadTasks) {
				registries.put(entry.registry.key(), entry.registry);
			}

			DynamicRegistrySetupCallback.EVENT.invoker().onRegistrySetup(new DynamicRegistryViewImpl(registries));
		}

		return original.call(contextRegistries, loadTasks);
	}
}
