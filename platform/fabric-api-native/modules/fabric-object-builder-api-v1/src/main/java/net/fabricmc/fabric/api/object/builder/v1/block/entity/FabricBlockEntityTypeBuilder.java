/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.block.entity;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.mojang.datafixers.types.Type;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.impl.object.builder.ExtendedBlockEntityType;

/**
 * A builder for {@link BlockEntityType}, because vanilla's own constructor takes the set of valid
 * blocks and there is no public way to add a block to an already-built type.
 *
 * <p>{@link #build()} returns an {@link ExtendedBlockEntityType}, which is
 * {@code BlockEntityType}'s subclass this module ships: it carries the
 * {@code canPotentiallyExecuteCommands} override, and its superclass constructor is reached through
 * the class tweaker's {@code accessible method ... BlockEntityType <init> (...)} directive.
 */
public final class FabricBlockEntityTypeBuilder<T extends BlockEntity> {
	private final Factory<? extends T> factory;
	private final Set<Block> blocks = new HashSet<>();
	private @Nullable Boolean canPotentiallyExecuteCommands = null;

	private FabricBlockEntityTypeBuilder(Factory<? extends T> factory) {
		this.factory = factory;
	}

	public static <T extends BlockEntity> FabricBlockEntityTypeBuilder<T> create(Factory<? extends T> factory, Block... blocks) {
		return new FabricBlockEntityTypeBuilder<T>(factory).addBlocks(blocks);
	}

	public FabricBlockEntityTypeBuilder<T> addBlock(Block block) {
		this.blocks.add(block);
		return this;
	}

	public FabricBlockEntityTypeBuilder<T> addBlocks(Block... blocks) {
		Collections.addAll(this.blocks, blocks);
		return this;
	}

	public FabricBlockEntityTypeBuilder<T> addBlocks(Collection<? extends Block> blocks) {
		this.blocks.addAll(blocks);
		return this;
	}

	/**
	 * Sets whether this block entity's NBT may only be modified by an operator.
	 *
	 * @param canPotentiallyExecuteCommands the value {@link BlockEntityType#onlyOpCanSetNbt()} answers
	 * @return this builder
	 */
	public FabricBlockEntityTypeBuilder<T> canPotentiallyExecuteCommands(boolean canPotentiallyExecuteCommands) {
		this.canPotentiallyExecuteCommands = canPotentiallyExecuteCommands;
		return this;
	}

	public BlockEntityType<T> build() {
		return new ExtendedBlockEntityType<>(this.factory::create, new HashSet<>(this.blocks), this.canPotentiallyExecuteCommands);
	}

	/**
	 * @deprecated Use {@link #build()} instead; the datafixer type argument has had no effect for a
	 *         long time. Kept because upstream keeps it.
	 */
	@Deprecated
	public BlockEntityType<T> build(@Nullable Type<?> type) {
		return this.build();
	}

	@FunctionalInterface
	public interface Factory<T extends BlockEntity> {
		T create(BlockPos pos, BlockState state);
	}
}
