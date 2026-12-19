/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityType.BlockEntitySupplier;

import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityType;

/**
 * The only implementation of {@link FabricBlockEntityType#addValidBlock}.
 *
 * <p>The class tweaker injects {@code FabricBlockEntityType} into {@code BlockEntityType}; this mixin
 * supplies the method and makes the valid-block set mutable, because vanilla stores whatever set it
 * was constructed with - which for {@code BlockEntityType.of(...)} and for a mod's own builder is
 * often an immutable one.
 *
 * <p><b>The one bare-name selector in this module that is genuinely ambiguous.</b>
 * {@code @Inject(method = "<init>")} carries NO descriptor, and the DEPLOYED host declares FOUR
 * constructors where vanilla declares one:
 *
 * <pre>
 *   [0] (BlockEntitySupplier, Set)V        &lt;- what the handler's own parameters match
 *   [1] (BlockEntitySupplier, Set, Z)V
 *   [2] (BlockEntitySupplier, Block[])V
 *   [3] (BlockEntitySupplier, Z, Block[])V
 * </pre>
 *
 * <p>{@code TargetSelectors.findRootTargets} iterates {@code targetClassNode.methods} in class-file
 * order and breaks at the first match because {@code Quantifier.DEFAULT.getClampedMax()} is 1 - so
 * the injector binds to [0], which is the constructor the handler was written for. That is a
 * MEASURED coincidence of ordering rather than a selection by signature, and
 * {@code ContractCheck OBB4} re-reads all four descriptors and the index of the two-argument one on
 * every build so that a future patch which reorders them fails the build instead of silently
 * retargeting the injector at a constructor whose argument list does not match the handler.
 */
@Mixin(BlockEntityType.class)
public class BlockEntityTypeMixin<T extends BlockEntity> implements FabricBlockEntityType {
	@Mutable
	@Shadow
	@Final
	private Set<Block> validBlocks;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void mutableBlocks(BlockEntitySupplier<? extends T> factory, Set<Block> blocks, CallbackInfo ci) {
		if (!(this.validBlocks instanceof HashSet)) {
			this.validBlocks = new HashSet<>(this.validBlocks);
		}
	}

	@Override
	public void addValidBlock(Block block) {
		Objects.requireNonNull(block, "block");
		this.validBlocks.add(block);
	}
}
