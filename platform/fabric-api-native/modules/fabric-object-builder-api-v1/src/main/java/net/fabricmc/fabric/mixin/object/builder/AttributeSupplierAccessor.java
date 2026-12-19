/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;

/**
 * Reads {@code AttributeSupplier.instances}.
 *
 * <p>Hand-verified against the DEPLOYED jar, because nothing static covers {@code @Accessor}: Mixin
 * resolves an accessor getter by a name-plus-descriptor selector built from the accessor's OWN return
 * type ({@code AccessorInfo.initTargetFieldType} returns {@code this.returnType} for a getter, and
 * {@code initTarget} turns it into {@code new MemberInfo(name, null, targetFieldType.getDescriptor())}).
 * The deployed field is {@code private final Map<...> instances} - descriptor {@code Ljava/util/Map;}
 * - which is what this accessor declares. Its sibling {@code AttributeSupplierBuilderAccessor} is
 * DELETED for exactly this reason: the host changed that field's descriptor from
 * {@code Lcom/google/common/collect/ImmutableMap$Builder;} to {@code Ljava/util/Map;}, so the accessor
 * would resolve zero times and, under required:true, abort the launch.
 */
@Mixin(AttributeSupplier.class)
public interface AttributeSupplierAccessor {
	@Accessor("instances")
	Map<Holder<Attribute>, AttributeInstance> getInstances();
}
