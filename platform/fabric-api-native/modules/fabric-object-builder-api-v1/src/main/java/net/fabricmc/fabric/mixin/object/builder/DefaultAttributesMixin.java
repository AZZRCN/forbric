/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import java.util.IdentityHashMap;
import java.util.Map;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;

/**
 * Replaces vanilla's {@code SUPPLIERS} map with an {@link IdentityHashMap} at the TAIL of the target's
 * class initialiser.
 *
 * <p>The selector is {@code "<clinit>*"}, which is NOT a literal name. Measured from the DEPLOYED
 * Mixin: {@code MemberInfo.parse} strips a trailing {@code '*'} and sets the quantifier to
 * {@code Quantifier.ANY}, so the selector is the name {@code <clinit>} with no match cap - and the
 * deployed {@code DefaultAttributes} declares exactly one {@code <clinit>}. MixinScope reports this
 * row as {@code TARGET_METHOD_ABSENT_BOTH} because it treats the {@code '*'} as part of the name; that
 * is a modelling gap in the measurement tool, and the correction is recorded rather than silently
 * worked around.
 *
 * <p>{@code @Shadow} cannot see a superclass field, and {@code SUPPLIERS} is declared by
 * {@code DefaultAttributes} itself (its superclass is {@code Object}), so the shadow resolves where
 * Mixin looks for it.
 */
@Mixin(DefaultAttributes.class)
public abstract class DefaultAttributesMixin {
	@Shadow
	@Final
	@Mutable
	private static Map<EntityType<? extends LivingEntity>, AttributeSupplier> SUPPLIERS;

	@Inject(method = "<clinit>*", at = @At("TAIL"))
	private static void injectAttributes(CallbackInfo ci) {
		SUPPLIERS = new IdentityHashMap<>(SUPPLIERS);
	}
}
