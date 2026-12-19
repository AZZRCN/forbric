/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.impl.object.builder;

import java.util.Set;

import org.jspecify.annotations.Nullable;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;

/**
 * The concrete {@link BlockEntityType} that
 * {@code net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityTypeBuilder#build}
 * returns.
 *
 * <p>It exists for one override: vanilla 26.2 made {@code onlyOpCanSetNbt} a constructor argument of
 * {@code BlockEntityType}, and this subclass is how Fabric's builder starts passing it without
 * changing the two-argument constructor's meaning. Named and placed exactly as upstream ships it, so
 * a mod that does {@code type instanceof ExtendedBlockEntityType} keeps working.
 */
public class ExtendedBlockEntityType<T extends BlockEntity> extends BlockEntityType<T> {
	private final @Nullable Boolean canPotentiallyExecuteCommands;

	public ExtendedBlockEntityType(BlockEntitySupplier<? extends T> factory, Set<Block> blocks, @Nullable Boolean canPotentiallyExecuteCommands) {
		super(factory, blocks);
		this.canPotentiallyExecuteCommands = canPotentiallyExecuteCommands;
	}

	@Override
	public boolean onlyOpCanSetNbt() {
		return this.canPotentiallyExecuteCommands != null ? this.canPotentiallyExecuteCommands : super.onlyOpCanSetNbt();
	}
}
