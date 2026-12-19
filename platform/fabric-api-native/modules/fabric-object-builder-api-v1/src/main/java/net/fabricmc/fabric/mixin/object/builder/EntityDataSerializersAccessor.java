/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.util.CrudeIncrementalIntIdentityHashBiMap;

/**
 * Reads {@code EntityDataSerializers.SERIALIZERS} - the map whose raw integer id is what crosses the
 * wire.
 *
 * <p>Hand-verified against the DEPLOYED jar: the field is
 * {@code private static final CrudeIncrementalIntIdentityHashBiMap<EntityDataSerializer<?>> SERIALIZERS}
 * with descriptor {@code Lnet/minecraft/util/CrudeIncrementalIntIdentityHashBiMap;} - unchanged by
 * NeoForge's patch - and this accessor's own return type is that same type, which is what Mixin builds
 * the field selector from.
 */
@Mixin(EntityDataSerializers.class)
public interface EntityDataSerializersAccessor {
	@Accessor("SERIALIZERS")
	static CrudeIncrementalIntIdentityHashBiMap<EntityDataSerializer<?>> fabric_getDataHandlers() {
		throw new AssertionError("Untransformed @Accessor");
	}
}
