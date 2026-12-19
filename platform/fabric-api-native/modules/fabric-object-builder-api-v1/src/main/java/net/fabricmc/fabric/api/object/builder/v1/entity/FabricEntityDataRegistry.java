/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.entity;

import org.jspecify.annotations.Nullable;

import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.impl.object.builder.FabricEntityDataRegistryImpl;

/**
 * Registration and lookup for {@link EntityDataSerializer}s that may be sent over the network.
 *
 * <p>A serializer registered here is reordered into {@code EntityDataSerializers.SERIALIZERS} so that
 * vanilla and modded serializers keep disjoint raw ids, which is what makes a modded serializer safe
 * to send. The reordering is driven by {@code RegistryIdRemapCallback} from
 * {@code fabric-registry-sync-v0}, which this module declares as a dependency.
 */
public final class FabricEntityDataRegistry {
	private FabricEntityDataRegistry() {
	}

	public static void register(Identifier id, EntityDataSerializer<?> handler) {
		FabricEntityDataRegistryImpl.register(id, handler);
	}

	public static @Nullable EntityDataSerializer<?> get(Identifier id) {
		return FabricEntityDataRegistryImpl.get(id);
	}

	public static @Nullable Identifier getId(EntityDataSerializer<?> handler) {
		return FabricEntityDataRegistryImpl.getId(handler);
	}
}
