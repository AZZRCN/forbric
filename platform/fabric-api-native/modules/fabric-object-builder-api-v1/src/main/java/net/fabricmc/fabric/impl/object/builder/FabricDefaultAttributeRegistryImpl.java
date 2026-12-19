/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.impl.object.builder;

import java.util.function.Predicate;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;

import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.fabricmc.fabric.mixin.object.builder.DefaultAttributesAccessor;

/**
 * The implementation half of {@link FabricDefaultAttributeRegistry#MODIFY}.
 *
 * <h2>The one divergence from upstream's source, and it is a measured obsoletion</h2>
 *
 * <p>Upstream builds a fresh supplier from an existing one through two accessors: it reads
 * {@code AttributeSupplier.Builder.builder} (declared to return
 * {@code com.google.common.collect.ImmutableMap$Builder}) and {@code AttributeSupplier.instances}.
 * On the DEPLOYED host that first accessor cannot resolve, and the launch would abort:
 *
 * <ul>
 *   <li>VANILLA: {@code AttributeSupplier$Builder.builder} has descriptor
 *       {@code Lcom/google/common/collect/ImmutableMap$Builder;} - which is exactly what upstream's
 *       accessor declares.</li>
 *   <li>DEPLOYED: the same field has descriptor {@code Ljava/util/Map;} (a {@code HashMap}), and the
 *       class has gained a {@code List<AttributeSupplier$Builder> others}.</li>
 *   <li>Mixin resolves an {@code @Accessor} getter by a name+descriptor selector built from the
 *       accessor's OWN return type: {@code AccessorInfo.initTargetFieldType()} returns
 *       {@code this.returnType} for a field getter, and {@code initTarget()} builds
 *       {@code new MemberInfo(name, null, targetFieldType.getDescriptor())}. Zero fields match, and
 *       {@code findTarget} calls {@code Result.getSingleResult(true)}, which throws. Under
 *       {@code required: true} that is a launch failure, not a silent miss.</li>
 * </ul>
 *
 * <p>So {@code AttributeSupplierBuilderAccessor} is deleted, and the host's own public
 * {@code AttributeSupplier.Builder(AttributeSupplier)} constructor does the job instead. That
 * constructor is NOT in vanilla - it is part of the same patch that changed the field - and its
 * bytecode is measured to be exactly what upstream's two-accessor dance produced:
 *
 * <pre>
 *   this.builder = new HashMap&lt;&gt;();
 *   this.others  = new ArrayList&lt;&gt;();
 *   this.builder.putAll(attributeSupplier.instances);
 * </pre>
 *
 * <p>{@code AttributeSupplierAccessor} is kept even though this class no longer needs it: its field
 * ({@code instances}, descriptor {@code Ljava/util/Map;}) is unchanged by the patch and it resolves.
 */
public final class FabricDefaultAttributeRegistryImpl {
	public static void invokeModify() {
		FabricDefaultAttributeRegistry.MODIFY.invoker().modify(new ModifyContextImpl());
	}

	private static AttributeSupplier.Builder createFromExistingSupplier(AttributeSupplier supplier) {
		return new AttributeSupplier.Builder(supplier);
	}

	private FabricDefaultAttributeRegistryImpl() {
	}

	static class ModifyContextImpl implements FabricDefaultAttributeRegistry.ModifyContext {
		@Override
		public void modify(Predicate<EntityType<? extends LivingEntity>> entityTypePredicate,
				FabricDefaultAttributeRegistry.ModifyConsumer consumer) {
			DefaultAttributesAccessor.getRegistry().forEach((type, supplier) -> {
				if (entityTypePredicate.test(type)) {
					AttributeSupplier.Builder builder = FabricDefaultAttributeRegistryImpl.createFromExistingSupplier(supplier);
					consumer.accept(type, builder);
					DefaultAttributesAccessor.getRegistry().put(type, builder.build());
				}
			});
		}
	}
}
