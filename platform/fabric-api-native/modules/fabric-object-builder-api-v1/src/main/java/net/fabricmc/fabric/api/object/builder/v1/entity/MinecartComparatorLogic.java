/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Supplies the comparator output for a minecart that is sitting on a detector rail.
 *
 * @param <T> the minecart type this logic is registered for
 */
@FunctionalInterface
public interface MinecartComparatorLogic<T extends AbstractMinecart> {
	int getComparatorValue(T minecart, BlockState state, BlockPos pos);
}
