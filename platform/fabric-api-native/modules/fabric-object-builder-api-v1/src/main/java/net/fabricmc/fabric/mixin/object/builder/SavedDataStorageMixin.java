/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.DataFixer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.storage.SavedDataStorage;

/**
 * Tolerates a {@code null} {@link DataFixTypes} when reading a saved-data file from disk.
 *
 * <p>The package of the target is a 26.2 move: upstream's own source (and the first draft of this
 * module's) names {@code net.minecraft.world.storage.SavedDataStorage}, which does not exist in the
 * deployed jar. The deployed name is {@code net.minecraft.world.level.storage.SavedDataStorage}; the
 * constant pool of the shipped upstream class is what the module follows, and the class tweaker and
 * this file agree with it.
 *
 * <p>Measured: the deployed {@code SavedDataStorage} declares exactly ONE method named
 * {@code readTagFromDisk}, and that method contains exactly ONE
 * {@code invokevirtual DataFixTypes.update(DataFixer,CompoundTag,II)} (offset 123).
 */
@Mixin(SavedDataStorage.class)
class SavedDataStorageMixin {
	@WrapOperation(method = "readTagFromDisk", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/util/datafix/DataFixTypes;update(Lcom/mojang/datafixers/DataFixer;Lnet/minecraft/nbt/CompoundTag;II)Lnet/minecraft/nbt/CompoundTag;"))
	private CompoundTag handleNullDataFixType(DataFixTypes dataFixTypes, DataFixer dataFixer, CompoundTag nbt, int oldVersion, int newVersion,
			Operation<CompoundTag> original) {
		return dataFixTypes == null ? nbt : original.call(dataFixTypes, dataFixer, nbt, oldVersion, newVersion);
	}
}
