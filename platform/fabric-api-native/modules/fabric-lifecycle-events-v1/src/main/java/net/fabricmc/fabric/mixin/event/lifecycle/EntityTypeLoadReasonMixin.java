package net.fabricmc.fabric.mixin.event.lifecycle;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;

import net.fabricmc.fabric.impl.event.lifecycle.EntityLoadDataSink;

/** Records the spawn reason at the only place it exists: the creation call. */
@Mixin(EntityType.class)
public abstract class EntityTypeLoadReasonMixin {
    @Inject(method = "create(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/EntitySpawnReason;)Lnet/minecraft/world/entity/Entity;",
            at = @At("RETURN"))
    private void forbric$recordSpawnReason(Level level, EntitySpawnReason reason,
            CallbackInfoReturnable<Entity> cir) {
        if (cir.getReturnValue() instanceof EntityLoadDataSink sink) {
            sink.forbric$mark(reason, false);
        }
    }
}