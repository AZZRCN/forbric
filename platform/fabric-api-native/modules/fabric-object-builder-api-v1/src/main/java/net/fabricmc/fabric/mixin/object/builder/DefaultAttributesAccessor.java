/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;

/**
 * Reads {@code DefaultAttributes.SUPPLIERS}, the table {@code FabricDefaultAttributeRegistry.register}
 * writes into and the table {@code FabricDefaultAttributeRegistryImpl.ModifyContextImpl} iterates.
 *
 * <p>Hand-verified against the DEPLOYED jar: the field is
 * {@code private static final Map<EntityType<? extends LivingEntity>, AttributeSupplier> SUPPLIERS}
 * with descriptor {@code Ljava/util/Map;} - unchanged by NeoForge's patch - and this accessor's own
 * return type is {@code Map}, which is what Mixin builds the field selector from.
 */
@Mixin(DefaultAttributes.class)
public interface DefaultAttributesAccessor {
	@Accessor("SUPPLIERS")
	static Map<EntityType<? extends LivingEntity>, AttributeSupplier> getRegistry() {
		throw new AssertionError("mixin dummy");
	}
}
