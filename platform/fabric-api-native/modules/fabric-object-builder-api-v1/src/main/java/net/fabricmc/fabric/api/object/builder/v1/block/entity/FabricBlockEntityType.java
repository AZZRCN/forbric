/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.block.entity;

import net.minecraft.world.level.block.Block;

/**
 * An interface implemented by {@link net.minecraft.world.level.block.entity.BlockEntityType} on this
 * host, so that a block entity type built before every one of its blocks existed can still be told
 * about them.
 *
 * <p>The default throws rather than doing nothing, and that is upstream's contract: the class tweaker
 * injects this interface into {@code BlockEntityType} and
 * {@code net.fabricmc.fabric.mixin.object.builder.BlockEntityTypeMixin} supplies the only real
 * implementation. If that mixin is missing a mod sees {@code AssertionError("Implemented in Mixin")}
 * instead of a working method - loud, and identical to upstream.
 */
public interface FabricBlockEntityType {
	default void addValidBlock(Block block) {
		throw new AssertionError("Implemented in Mixin");
	}
}
