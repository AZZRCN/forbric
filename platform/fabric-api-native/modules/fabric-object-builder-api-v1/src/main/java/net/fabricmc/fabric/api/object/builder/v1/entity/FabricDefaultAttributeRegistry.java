/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.entity;

import java.util.Collection;
import java.util.function.Predicate;

import org.jetbrains.annotations.ApiStatus.NonExtendable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.mixin.object.builder.DefaultAttributesAccessor;

/**
 * Lets a mod register default attributes for an entity type, including its own.
 *
 * <p>Vanilla's {@code DefaultAttributes.SUPPLIERS} is a private static map populated from a static
 * initialiser. This module reaches it through {@link DefaultAttributesAccessor} and
 * {@code DefaultAttributesMixin}, which replaces the map with an {@code IdentityHashMap} at the tail
 * of the target's {@code <clinit>} - so registration by identity behaves the way
 * {@code EntityType} constants do, rather than by {@code equals}.
 *
 * <p>{@link #MODIFY} is the one event this module publishes. It is fired from
 * {@code BuiltInRegistriesMixin} at the HEAD of {@code BuiltInRegistries.freeze()}, which is the
 * moment vanilla's own attribute table stops accepting entries.
 */
public final class FabricDefaultAttributeRegistry {
	private static final Logger LOGGER = LoggerFactory.getLogger(FabricDefaultAttributeRegistry.class);

	/**
	 * An event that lets a mod modify an already-registered default attribute supplier.
	 */
	public static final Event<ModifyDefaultAttribute> MODIFY = EventFactory.createArrayBacked(ModifyDefaultAttribute.class,
			listeners -> context -> {
				for (ModifyDefaultAttribute listener : listeners) {
					listener.modify(context);
				}
			});

	private FabricDefaultAttributeRegistry() {
	}

	public static void register(EntityType<? extends LivingEntity> type, AttributeSupplier.Builder builder) {
		register(type, builder.build());
	}

	public static void register(EntityType<? extends LivingEntity> type, AttributeSupplier container) {
		if (DefaultAttributesAccessor.getRegistry().put(type, container) != null) {
			LOGGER.debug("Overriding existing registration for entity type {}", BuiltInRegistries.ENTITY_TYPE.getKey(type));
		}
	}

	@FunctionalInterface
	public interface ModifyConsumer {
		void accept(EntityType<? extends LivingEntity> entityType, AttributeSupplier.Builder builder);
	}

	@NonExtendable
	public interface ModifyContext {
		void modify(Predicate<EntityType<? extends LivingEntity>> entityTypePredicate, ModifyConsumer consumer);

		default void modify(EntityType<? extends LivingEntity> entityType, ModifyConsumer consumer) {
			this.modify(Predicate.isEqual(entityType), consumer);
		}

		default void modify(Collection<EntityType<? extends LivingEntity>> entityTypes, ModifyConsumer consumer) {
			this.modify(entityTypes::contains, consumer);
		}

		default void modifyAll(ModifyConsumer consumer) {
			this.modify(entityType -> true, consumer);
		}
	}

	@FunctionalInterface
	public interface ModifyDefaultAttribute {
		void modify(ModifyContext context);
	}
}
