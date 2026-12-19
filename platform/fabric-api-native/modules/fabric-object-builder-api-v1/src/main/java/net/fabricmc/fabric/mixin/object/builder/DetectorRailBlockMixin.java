/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import java.util.List;
import java.util.function.Predicate;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DetectorRailBlock;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.object.builder.v1.entity.MinecartComparatorLogicRegistry;

/**
 * The firing point for {@code MinecartComparatorLogicRegistry}: a detector rail's comparator output.
 *
 * <p>Measured: the deployed {@code DetectorRailBlock} declares exactly ONE method named
 * {@code getAnalogOutputSignal}. Its superclass {@code BlockBehaviour} declares one with the same
 * descriptor, but {@code TargetSelectors.findRootTargets} iterates the TARGET CLASS's own members
 * only, so the inherited one is not a candidate and the bare-name selector is unambiguous.
 *
 * <p>{@code @Shadow} here names a method DECLARED BY {@code DetectorRailBlock} itself (access
 * 0x4 = protected in the deployed jar), so the shadow resolves; had it been inherited the shadow
 * would have failed the launch.
 */
@Mixin(DetectorRailBlock.class)
public abstract class DetectorRailBlockMixin {
	@Shadow
	protected abstract <T extends AbstractMinecart> List<T> getInteractingMinecartOfType(Level level, BlockPos pos, Class<T> cartClass, Predicate<Entity> predicate);

	@Inject(at = @At("HEAD"), method = "getAnalogOutputSignal", cancellable = true)
	private void getCustomComparatorOutput(BlockState state, Level level, BlockPos pos, Direction direction, CallbackInfoReturnable<Integer> cir) {
		if (state.getValue(DetectorRailBlock.POWERED)) {
			for (AbstractMinecart cart : this.getInteractingMinecartOfType(level, pos, AbstractMinecart.class,
					entity -> MinecartComparatorLogicRegistry.getCustomComparatorLogic(entity.getType()) != null)) {
				int comparatorValue = MinecartComparatorLogicRegistry.getCustomComparatorLogic(cart.getType()).getComparatorValue(cart, state, pos);

				if (comparatorValue >= 0) {
					cir.setReturnValue(comparatorValue);
					break;
				}
			}
		}
	}
}
