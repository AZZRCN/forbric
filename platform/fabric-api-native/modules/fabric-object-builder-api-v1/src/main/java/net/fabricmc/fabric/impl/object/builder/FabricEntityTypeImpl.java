/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.impl.object.builder;

import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.jspecify.annotations.Nullable;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnPlacementType;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.entity.EntityType.EntityFactory;
import net.minecraft.world.entity.SpawnPlacements.SpawnPredicate;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.level.levelgen.Heightmap.Types;

import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricEntityType;

/**
 * The implementation half of {@link FabricEntityType.Builder}.
 *
 * <p>{@code EntityTypeBuilderMixin} implements this interface on {@code EntityType$Builder} and holds
 * one {@code Living} and one {@code Mob} instance as {@code @Unique} fields; at the END of
 * {@code EntityType.Builder.build(ResourceKey)} the mixin hands the produced {@code EntityType} to
 * {@link Builder.Living#onBuild}, which is what actually calls
 * {@link FabricDefaultAttributeRegistry#register} and {@link SpawnPlacements#register}.
 *
 * <p>{@code SpawnPlacements.register} is private in the deployed game; the class tweaker widens it.
 */
public interface FabricEntityTypeImpl {
	void fabric_setAlwaysUpdateVelocity(@Nullable Boolean alwaysUpdateVelocity);

	void fabric_setCanPotentiallyExecuteCommands(@Nullable Boolean canPotentiallyExecuteCommands);

	interface Builder {
		void fabric_setLivingEntityBuilder(Living<? extends LivingEntity> livingBuilder);

		void fabric_setMobEntityBuilder(Mob<? extends net.minecraft.world.entity.Mob> mobBuilder);

		static <T extends LivingEntity> EntityType.Builder<T> createLiving(EntityFactory<T> factory, MobCategory mobCategory,
				UnaryOperator<FabricEntityType.Builder.Living<T>> livingBuilder) {
			EntityType.Builder<T> builder = EntityType.Builder.of(factory, mobCategory);
			Living<T> builderImpl = new Living<>();
			livingBuilder.apply(builderImpl);
			((FabricEntityTypeImpl.Builder) builder).fabric_setLivingEntityBuilder(builderImpl);
			return builder;
		}

		static <T extends net.minecraft.world.entity.Mob> EntityType.Builder<T> createMob(EntityFactory<T> factory, MobCategory mobCategory,
				UnaryOperator<FabricEntityType.Builder.Mob<T>> mobBuilder) {			EntityType.Builder<T> builder = EntityType.Builder.of(factory, mobCategory);
			Mob<T> builderImpl = new Mob<>();
			mobBuilder.apply(builderImpl);
			((FabricEntityTypeImpl.Builder) builder).fabric_setMobEntityBuilder(builderImpl);
			return builder;
		}

		sealed class Living<T extends LivingEntity> implements FabricEntityType.Builder.Living<T> permits Mob {
			private @Nullable Supplier<AttributeSupplier.Builder> defaultAttributeBuilder;

			@Override
			public FabricEntityType.Builder.Living<T> defaultAttributes(Supplier<AttributeSupplier.Builder> defaultAttributeBuilder) {
				Objects.requireNonNull(defaultAttributeBuilder, "Cannot set null attribute builder");
				this.defaultAttributeBuilder = defaultAttributeBuilder;
				return this;
			}

			public void onBuild(EntityType<T> type) {
				if (this.defaultAttributeBuilder != null) {
					FabricDefaultAttributeRegistry.register(type, this.defaultAttributeBuilder.get());
				}
			}
		}

		final class Mob<T extends net.minecraft.world.entity.Mob> extends Living<T> implements FabricEntityType.Builder.Mob<T> {
			private SpawnPlacementType placementType;
			private Types placementHeightmap;
			private SpawnPredicate<T> spawnPredicate;

			@Override
			public FabricEntityType.Builder.Mob<T> spawnPlacement(SpawnPlacementType placementType, Types heightmap, SpawnPredicate<T> spawnPredicate) {
				this.placementType = Objects.requireNonNull(placementType, "Placement type cannot be null.");
				this.placementHeightmap = Objects.requireNonNull(heightmap, "Heightmap type cannot be null.");
				this.spawnPredicate = Objects.requireNonNull(spawnPredicate, "Spawn predicate cannot be null.");
				return this;
			}

			@Override
			public FabricEntityType.Builder.Mob<T> defaultAttributes(Supplier<AttributeSupplier.Builder> defaultAttributeBuilder) {
				super.defaultAttributes(defaultAttributeBuilder);
				return this;
			}

			@Override
			public void onBuild(EntityType<T> type) {
				super.onBuild(type);

				if (this.spawnPredicate != null) {
					SpawnPlacements.register(type, this.placementType, this.placementHeightmap, this.spawnPredicate);
				}
			}
		}
	}
}
