/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.EntityDataSerializers;

import net.fabricmc.fabric.impl.object.builder.FabricEntityDataRegistryImpl;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Stores vanilla's serializers at the TAIL of {@code EntityDataSerializers.<clinit>}, and refuses a
 * later direct {@code registerSerializer} call in a development environment.
 *
 * <p>Measured: the deployed {@code EntityDataSerializers} declares exactly one {@code <clinit>} and
 * exactly one {@code registerSerializer(EntityDataSerializer)} (access 0x20009: public static and
 * ASM's ACC_DEPRECATED, which NeoForge's patch adds - a flag Mixin ignores).
 *
 * <p>The second handler is deliberately a no-op outside a development environment, so it is faithful
 * rather than a stub: upstream guards it with the same
 * {@code FabricLoader.getInstance().isDevelopmentEnvironment()} call.
 */
@Mixin(EntityDataSerializers.class)
abstract class EntityDataSerializersMixin {
	@Inject(method = "<clinit>", at = @At("TAIL"))
	private static void storeVanillaHandlers(CallbackInfo ci) {
		FabricEntityDataRegistryImpl.storeVanillaHandlers();
	}

	@Inject(method = "registerSerializer(Lnet/minecraft/network/syncher/EntityDataSerializer;)V", at = @At("HEAD"))
	private static void onHeadRegister(EntityDataSerializer<?> handler, CallbackInfo ci) {
		if (FabricEntityDataRegistryImpl.hasStoredVanillaHandlers() && FabricLoader.getInstance().isDevelopmentEnvironment()) {
			throw new IllegalStateException("Tried to register entity data serializer " + handler
					+ " using registerSerializer.registerSerializer. This is not allowed as it can lead to"
					+ " desynchronization issues; use FabricEntityDataRegistry.register instead.");
		}
	}
}
