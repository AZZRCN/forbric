/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.mixin.object.builder;

import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.datafixers.DSL.TypeReference;
import com.mojang.datafixers.types.Type;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;

import net.fabricmc.fabric.api.object.builder.v1.entity.FabricEntityType;
import net.fabricmc.fabric.impl.object.builder.FabricEntityTypeImpl;

/**
 * The bridge that makes {@code FabricEntityType.Builder}'s four methods real.
 *
 * <h2>The four {@code @Unique} INSTANCE fields, and why they are benign here</h2>
 *
 * <p>All four are declared with an explicit {@code = null} initialiser. A {@code @Unique} instance
 * field's initialiser is merged into the target as a field but its <b>initialiser is not written</b>
 * on this host (the shape that cost {@code fabric-registry-sync-v0} a launch, and that
 * {@code fabric-creative-tab-api-v1} found silently harmless for an {@code int} because the JVM
 * default happened to be the legitimate value). Here the dropped write is {@code aconst_null;
 * putfield}, and the JVM default for a reference field is {@code null} as well - so the two states
 * are indistinguishable. That is a MEASUREMENT, not a reassurance: {@code ContractCheck OBB3} reads
 * this class file out of the shipped jar and requires every write to a {@code @Unique} instance field
 * inside {@code <init>} to be exactly {@code aconst_null; putfield}. The sibling
 * {@link EntityTypeMixin} declares its two {@code @Unique} fields with no initialiser at all, so
 * there is nothing to drop.
 *
 * <h2>The two injectors</h2>
 *
 * <p>{@code method = "build"} is a bare name. Measured: the deployed {@code EntityType$Builder}
 * declares exactly ONE method named {@code build} -
 * {@code public EntityType<T> build(ResourceKey<EntityType<?>>)} - so the selector is unambiguous and
 * the {@code @Inject} at RETURN and the {@code @WrapOperation} at the {@code Util.fetchChoiceType}
 * call site both land on it.
 */
@Mixin(EntityType.Builder.class)
public abstract class EntityTypeBuilderMixin<T extends Entity> implements FabricEntityType.Builder<T>, FabricEntityTypeImpl.Builder {
	@Unique
	private @Nullable Boolean alwaysUpdateVelocity = null;
	@Unique
	private @Nullable Boolean canPotentiallyExecuteCommands = null;
	@Unique
	private FabricEntityTypeImpl.Builder.Living<? extends LivingEntity> livingBuilder = null;
	@Unique
	private FabricEntityTypeImpl.Builder.Mob<? extends net.minecraft.world.entity.Mob> mobBuilder = null;

	@Shadow
	public abstract EntityType<T> build(ResourceKey<EntityType<?>> key);

	@Override
	public EntityType.Builder<T> alwaysUpdateVelocity(boolean alwaysUpdateVelocity) {
		this.alwaysUpdateVelocity = alwaysUpdateVelocity;
		// The (Object) hop is not decoration: at run time `this` IS the target, because Mixin merges
		// this class into it, and the bytecode below is a single `checkcast EntityType$Builder`.
		// javac cannot see that, and a direct class-to-class cast between two unrelated classes is a
		// compile error (JLS 5.5.1). Measured against the upstream class file with `javap -p -c`:
		// aload_0; checkcast net/minecraft/world/entity/EntityType$Builder; areturn - which is exactly
		// what this source emits.
		return (EntityType.Builder<T>) (Object) this;
	}

	@Override
	public EntityType.Builder<T> canPotentiallyExecuteCommands(boolean canPotentiallyExecuteCommands) {
		this.canPotentiallyExecuteCommands = canPotentiallyExecuteCommands;
		return (EntityType.Builder<T>) (Object) this;
	}

	@Inject(method = "build", at = @At("RETURN"))
	private void applyChildBuilders(ResourceKey<EntityType<?>> key, CallbackInfoReturnable<EntityType<T>> cir) {
		if (cir.getReturnValue() instanceof FabricEntityTypeImpl entityType) {
			entityType.fabric_setAlwaysUpdateVelocity(this.alwaysUpdateVelocity);
			entityType.fabric_setCanPotentiallyExecuteCommands(this.canPotentiallyExecuteCommands);

			if (this.livingBuilder != null) {
				this.livingBuilder.onBuild(castLiving(cir.getReturnValue()));
			}

			if (this.mobBuilder != null) {
				this.mobBuilder.onBuild(castMob(cir.getReturnValue()));
			}
		} else {
			throw new IllegalStateException("EntityType.Builder.build did not return a FabricEntityTypeImpl,"
					+ " so EntityTypeMixin did not apply and no default attribute or spawn placement can be"
					+ " registered for " + key);
		}
	}

	@Unique
	private static <T extends LivingEntity> EntityType<T> castLiving(EntityType<?> type) {
		return (EntityType<T>) type;
	}

	@Unique
	private static <T extends net.minecraft.world.entity.Mob> EntityType<T> castMob(EntityType<?> type) {
		return (EntityType<T>) type;
	}

	/**
	 * Feeds a modded entity type a {@code null} datafixer type, because {@code Util.fetchChoiceType}
	 * throws for a type that is not in the vanilla datafixer schema.
	 *
	 * <p>Measured: the deployed {@code EntityType$Builder.build} contains exactly ONE
	 * {@code invokestatic Util.fetchChoiceType(TypeReference,String)} (offset 17), so the
	 * {@code @WrapOperation} resolves once.
	 */
	@WrapOperation(method = "build", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/util/Util;fetchChoiceType(Lcom/mojang/datafixers/DSL$TypeReference;Ljava/lang/String;)Lcom/mojang/datafixers/types/Type;"))
	private @Nullable Type<?> allowNoModdedDatafixers(TypeReference typeReference, String id, Operation<Type<?>> original,
			@Local(argsOnly = true) ResourceKey<EntityType<?>> resourceKey) {
		return !resourceKey.identifier().getNamespace().equals("minecraft") ? null : original.call(typeReference, id);
	}

	@Override
	public void fabric_setLivingEntityBuilder(FabricEntityTypeImpl.Builder.Living<? extends LivingEntity> livingBuilder) {
		Objects.requireNonNull(livingBuilder, "Cannot set null living entity builder");
		this.livingBuilder = livingBuilder;
	}

	@Override
	public void fabric_setMobEntityBuilder(FabricEntityTypeImpl.Builder.Mob<? extends net.minecraft.world.entity.Mob> mobBuilder) {
		Objects.requireNonNull(mobBuilder, "Cannot set null mob entity builder");
		this.mobBuilder = mobBuilder;
	}
}
