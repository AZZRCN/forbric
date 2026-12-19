/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.entity.EntityType;

import net.fabricmc.fabric.impl.object.builder.FabricEntityTypeImpl;

/**
 * Carries the two values {@link EntityTypeBuilderMixin} copies onto the built type, and lets them win
 * over vanilla's own answers.
 *
 * <p>Both {@code @Unique} fields are declared <b>without</b> an initialiser, so this class is not an
 * instance of the dropped-initialiser defect shape at all.
 *
 * <p>Both selectors are bare names. Measured against the deployed jar: {@code EntityType} declares
 * exactly one method named {@code trackDeltas} ({@code public boolean trackDeltas()}) and exactly one
 * named {@code onlyOpCanSetNbt} ({@code public boolean onlyOpCanSetNbt()}). The similarly named
 * {@code defaultTrackDeltasSupplier} is a different name, and the {@code onlyOpCanSetNbt} FIELD is not
 * a method candidate.
 */
@Mixin(EntityType.class)
public abstract class EntityTypeMixin implements FabricEntityTypeImpl {
	@Unique
	private @Nullable Boolean alwaysUpdateVelocity;
	@Unique
	private @Nullable Boolean canPotentiallyExecuteCommands;

	@Inject(method = "trackDeltas", at = @At("HEAD"), cancellable = true)
	public void onAlwaysUpdateVelocity(CallbackInfoReturnable<Boolean> cir) {
		if (this.alwaysUpdateVelocity != null) {
			cir.setReturnValue(this.alwaysUpdateVelocity);
		}
	}

	@Inject(method = "onlyOpCanSetNbt", at = @At("HEAD"), cancellable = true)
	public void onCanPotentiallyExecuteCommands(CallbackInfoReturnable<Boolean> cir) {
		if (this.canPotentiallyExecuteCommands != null) {
			cir.setReturnValue(this.canPotentiallyExecuteCommands);
		}
	}

	@Override
	public void fabric_setAlwaysUpdateVelocity(@Nullable Boolean alwaysUpdateVelocity) {
		this.alwaysUpdateVelocity = alwaysUpdateVelocity;
	}

	@Override
	public void fabric_setCanPotentiallyExecuteCommands(@Nullable Boolean canPotentiallyExecuteCommands) {
		this.canPotentiallyExecuteCommands = canPotentiallyExecuteCommands;
	}
}
