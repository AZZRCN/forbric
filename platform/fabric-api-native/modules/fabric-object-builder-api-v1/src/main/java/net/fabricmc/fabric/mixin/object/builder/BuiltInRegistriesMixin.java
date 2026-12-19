/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.registries.BuiltInRegistries;

import net.fabricmc.fabric.impl.object.builder.FabricDefaultAttributeRegistryImpl;

/**
 * Fires {@code FabricDefaultAttributeRegistry.MODIFY} at the HEAD of {@code BuiltInRegistries.freeze()}.
 *
 * <p>Measured: the deployed {@code BuiltInRegistries} declares exactly ONE method named
 * {@code freeze} - {@code private static void freeze()} - so the bare-name selector is unambiguous.
 * Mixin may inject into a private static member; the access checks belong to the call site, not to
 * the transformation.
 */
@Mixin(BuiltInRegistries.class)
public class BuiltInRegistriesMixin {
	@Inject(method = "freeze", at = @At("HEAD"))
	private static void modifyAttributes(CallbackInfo ci) {
		FabricDefaultAttributeRegistryImpl.invokeModify();
	}
}
