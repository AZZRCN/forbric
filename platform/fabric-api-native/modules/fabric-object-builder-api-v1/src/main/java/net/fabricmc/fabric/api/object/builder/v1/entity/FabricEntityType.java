/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.entity;

import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnPlacementType;
import net.minecraft.world.entity.SpawnPlacements.SpawnPredicate;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.EntityType.EntityFactory;
import net.minecraft.world.level.levelgen.Heightmap.Types;

import net.fabricmc.fabric.impl.object.builder.FabricEntityTypeImpl;

/**
 * Extends {@link EntityType.Builder} with the pieces vanilla's builder has no setter for.
 *
 * <p>{@code EntityType$Builder} is injected with this interface by the class tweaker and
 * {@code EntityTypeBuilderMixin} supplies the implementations, so
 * {@code EntityType.Builder.of(...).alwaysUpdateVelocity(true)} works on this host exactly as it does
 * on Fabric's own loader.
 *
 * <p>{@link Builder#createLiving} and {@link Builder#createMob} are the entry points that make
 * {@code defaultAttributes} and {@code spawnPlacement} reachable without a mod having to call the two
 * separate registries itself.
 */
public interface FabricEntityType {
	interface Builder<T extends Entity> {
		default EntityType.Builder<T> alwaysUpdateVelocity(boolean alwaysUpdateVelocity) {
			throw new AssertionError("Implemented in Mixin");
		}

		default EntityType.Builder<T> canPotentiallyExecuteCommands(boolean canPotentiallyExecuteCommands) {
			throw new AssertionError("Implemented in Mixin");
		}

		static <T extends LivingEntity> EntityType.Builder<T> createLiving(EntityFactory<T> factory, MobCategory mobCategory,
				UnaryOperator<Builder.Living<T>> livingBuilder) {
			return FabricEntityTypeImpl.Builder.createLiving(factory, mobCategory, livingBuilder);
		}

		static <T extends net.minecraft.world.entity.Mob> EntityType.Builder<T> createMob(EntityFactory<T> factory, MobCategory mobCategory,
				UnaryOperator<Builder.Mob<T>> mobBuilder) {
			return FabricEntityTypeImpl.Builder.createMob(factory, mobCategory, mobBuilder);
		}

		interface Living<T extends LivingEntity> {
			Builder.Living<T> defaultAttributes(Supplier<AttributeSupplier.Builder> defaultAttributeBuilder);
		}

		// `Mob` here would resolve to THIS interface, not to net.minecraft.world.entity.Mob, so the
		// bound and the return type below are written out in full. Upstream's own jar is what settles
		// it: javap -p -s reports the interface's own bound as
		// <T extends net.minecraft.world.entity.Mob> and spawnPlacement's parameter as
		// SpawnPlacements$SpawnPredicate<T> whose T is bounded by Entity - which only type-checks if
		// the binder really is the vanilla Mob.
		interface Mob<T extends net.minecraft.world.entity.Mob> extends Builder.Living<T> {
			Builder.Mob<T> spawnPlacement(SpawnPlacementType placementType, Types heightmap, SpawnPredicate<T> spawnPredicate);

			@Override
			Builder.Mob<T> defaultAttributes(Supplier<AttributeSupplier.Builder> defaultAttributeBuilder);
		}
	}
}
