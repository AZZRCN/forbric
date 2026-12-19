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

package net.fabricmc.fabric.mixin.loot;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.serialization.DynamicOps;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.neoforged.neoforge.common.CommonHooks;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.Registry;
import net.minecraft.core.WritableRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.Validatable;

import net.fabricmc.fabric.api.loot.v3.FabricLootTableBuilder;
import net.fabricmc.fabric.api.loot.v3.LootTableEvents;
import net.fabricmc.fabric.api.loot.v3.LootTableSource;
import net.fabricmc.fabric.impl.loot.FabricLootTable;
import net.fabricmc.fabric.impl.loot.LootUtil;

/**
 * Implements the events from {@link LootTableEvents}.
 *
 * <h2>The two {@code lambda$scheduleRegistryLoad$0} handlers take the host's parameter order, which
 * is not upstream's</h2>
 * Upstream's handlers declare {@code (LootDataType, ResourceManager, RegistryOps, ...)}, because in
 * the mapping upstream is written against {@code scheduleRegistryLoad} takes its manager before its
 * ops. The deployed host takes them the other way round, measured with {@code javap} on
 * {@code minecraft-patched-26.2.0.88.jar}:
 *
 * <pre>{@code
 * $ javap -v -p -classpath minecraft-patched-26.2.0.88.jar net.minecraft.server.ReloadableServerRegistries
 *   private static net.minecraft.core.WritableRegistry lambda$scheduleRegistryLoad$0(net.minecraft.world.level.storage.loot.LootDataType, net.minecraft.resources.RegistryOps, net.minecraft.server.packs.resources.ResourceManager);
 *     descriptor: (Lnet/minecraft/world/level/storage/loot/LootDataType;Lnet/minecraft/resources/RegistryOps;Lnet/minecraft/server/packs/resources/ResourceManager;)Lnet/minecraft/core/WritableRegistry;
 *     LocalVariableTable:
 *       Start  Length  Slot  Name   Signature
 *           0      92     0  type   Lnet/minecraft/world/level/storage/loot/LootDataType;
 *           0      92     1   ops   Lnet/minecraft/resources/RegistryOps;
 *           0      92     2 manager   Lnet/minecraft/server/packs/resources/ResourceManager;
 *          24      68     4 elements   Ljava/util/Map;
 * }</pre>
 *
 * <p>The deployed patched sources say the same thing: {@code minecraft-patched-26.2.0.88-sources.jar},
 * {@code net/minecraft/server/ReloadableServerRegistries.java:58-59},
 * {@code scheduleRegistryLoad(LootDataType<T> type, RegistryOps<JsonElement> ops, ResourceManager manager, Executor taskExecutor)}.
 * Both handlers below therefore declare {@code (LootDataType, RegistryOps, ResourceManager, callback,
 * sugar)}. This is not cosmetic: Mixin passes the target's arguments <b>in order from the start</b>,
 * and a handler whose prefix is the right types in the wrong order compiles, resolves in static
 * analysis, and dies at APPLY under {@code injectors.defaultRequire = 1}. The variable each body
 * uses was moved with its type, not merely renamed: {@code modifyLootTable} reads
 * {@code registryOps} (and the {@code @Local elements}), {@code onLootTablesLoaded} reads
 * {@code lootDataType} and {@code resourceManager}, and both are still the same host arguments as
 * before.
 */
@Mixin(ReloadableServerRegistries.class)
abstract class ReloadableServerRegistriesMixin {
	/**
	 * Due to possible cross-thread handling, this uses WeakHashMap instead of ThreadLocal.
	 */
	@Unique
	private static final WeakHashMap<RegistryOps<JsonElement>, HolderLookup.Provider> WRAPPERS = new WeakHashMap<>();

	@WrapOperation(method = "reload", at = @At(value = "INVOKE", target = "Lnet/minecraft/core/HolderLookup$Provider;createSerializationContext(Lcom/mojang/serialization/DynamicOps;)Lnet/minecraft/resources/RegistryOps;"))
	private static RegistryOps<JsonElement> storeOps(HolderLookup.Provider holder, DynamicOps<JsonElement> ops, Operation<RegistryOps<JsonElement>> original) {
		RegistryOps<JsonElement> created = original.call(holder, ops);
		WRAPPERS.put(created, holder);
		return created;
	}

	@WrapOperation(method = "reload", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
	private static CompletableFuture<LayeredRegistryAccess<RegistryLayer>> removeOps(CompletableFuture<List<WritableRegistry<?>>> future, Function<? super List<WritableRegistry<?>>, ? extends LayeredRegistryAccess<RegistryLayer>> fn, Executor executor, Operation<CompletableFuture<LayeredRegistryAccess<RegistryLayer>>> original, @Local(name = "ops") RegistryOps<JsonElement> ops) {
		return original.call(future.thenApply(v -> {
			WRAPPERS.remove(ops);
			return v;
		}), fn, executor);
	}

	// ordinal = 1 is MEASURED, not a guess. javap -c of the patched
	// lambda$scheduleRegistryLoad$0 shows TWO Map.forEach instructions where upstream has one:
	//   offset 66 -> over `optionalMap` (the conditions NeoForge adds), which is filled BELOW by that very
	//                loop, so elements is still empty there;
	//   offset 80 -> over `elements`, the map this handler must rewrite.
	// With defaultRequire=1 the injector would fire at both sites; at the first one it is a silent no-op
	// today, but it would become a double REPLACE/MODIFY the moment anything pre-fills `elements`.
	// Pinning the second site is the honest expression of "modify the loaded tables", and if a future host
	// moves it, defaultRequire=1 turns that into a hard failure rather than a silent miss.
	@Inject(method = "lambda$scheduleRegistryLoad$0", at = @At(value = "INVOKE", target = "Ljava/util/Map;forEach(Ljava/util/function/BiConsumer;)V", ordinal = 1))
	private static <T extends Validatable> void modifyLootTable(LootDataType<T> lootDataType, RegistryOps<JsonElement> registryOps, ResourceManager resourceManager, CallbackInfoReturnable<WritableRegistry<?>> cir, @Local(name = "elements") Map<Identifier, T> elements) {
		elements.replaceAll((identifier, t) -> modifyLootTable(t, identifier, registryOps));
	}

	@Unique
	private static <T> T modifyLootTable(T value, Identifier id, RegistryOps<JsonElement> ops) {
		if (!(value instanceof LootTable table)) return value;

		ResourceKey<LootTable> key = ResourceKey.create(Registries.LOOT_TABLE, id);
		// Populated above.
		HolderLookup.Provider provider = WRAPPERS.get(ops);

		if (provider == null) {
			// MEASURED 2026-10-24 with javap -p -c -l of the patched ReloadableServerRegistries: the
			// LocalVariableTable names slot 7 "ops", and slot 7 holds the ConditionalOps the host builds at
			// offsets 59-62 - NOT the RegistryOps that createSerializationContext returned, which is what
			// the WRAPPERS map is keyed on. So on this host the map lookup misses and every REPLACE/MODIFY
			// listener used to receive a null HolderLookup.Provider (upstream never does: there the local
			// IS the ops). NeoForge ships the recovery for exactly this: CommonHooks.extractLookupProvider
			// walks back to the provider the ops was created from, and the patched lambda already calls it
			// itself at offset 25.
			provider = CommonHooks.extractLookupProvider(ops);
		}

		// Populated inside SimpleJsonResourceReloadListenerMixin
		LootTableSource source = LootUtil.SOURCES.get().getOrDefault(id, LootTableSource.DATA_PACK);
		// Invoke the REPLACE event for the current loot table.
		LootTable replacement = LootTableEvents.REPLACE.invoker().replaceLootTable(key, table, source, provider);

		if (replacement != null) {
			// Set the loot table to MODIFY to be the replacement loot table.
			// The MODIFY event will also see it as a replaced loot table via the source.
			table = replacement;
			source = LootTableSource.REPLACED;
		}

		// Turn the current table into a modifiable builder and invoke the MODIFY event.
		LootTable.Builder builder = FabricLootTableBuilder.copyOf(table);
		LootTableEvents.MODIFY.invoker().modifyLootTable(key, builder, source, provider);

		return (T) builder.build();
	}

	@SuppressWarnings("unchecked")
	@Inject(method = "lambda$scheduleRegistryLoad$0", at = @At("RETURN"))
	private static <T extends Validatable> void onLootTablesLoaded(LootDataType<T> lootDataType, RegistryOps<JsonElement> registryOps, ResourceManager resourceManager, CallbackInfoReturnable<WritableRegistry<?>> cir) {
		if (lootDataType != LootDataType.TABLE) return;

		Registry<LootTable> lootTableRegistry = (Registry<LootTable>) cir.getReturnValue();

		LootTableEvents.ALL_LOADED.invoker().onLootTablesLoaded(resourceManager, lootTableRegistry);
		LootUtil.SOURCES.remove();
		lootTableRegistry.listElements().forEach(reference -> ((FabricLootTable) reference.value()).fabric$setHolder(reference));
	}
}
