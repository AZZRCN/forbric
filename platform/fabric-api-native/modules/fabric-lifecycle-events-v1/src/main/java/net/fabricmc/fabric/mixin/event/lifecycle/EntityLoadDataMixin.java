package net.fabricmc.fabric.mixin.event.lifecycle;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;

import net.fabricmc.fabric.api.event.lifecycle.v1.EntityLoadData;
import net.fabricmc.fabric.impl.event.lifecycle.EntityLoadDataSink;

/**
 * Implements {@link EntityLoadData} on {@code Entity}.
 *
 * <p>{@code spawnReason} is recorded by {@code EntityTypeLoadReasonMixin} at the creation call, where it is the
 * only place the value exists. {@code isLoadedFromDisk} is set here: an entity that goes through {@code load}
 * came from a saved chunk.
 */
@Mixin(Entity.class)
public abstract class EntityLoadDataMixin implements EntityLoadData, EntityLoadDataSink {
    @Unique
    private EntitySpawnReason forbric$spawnReason;

    @Unique
    private boolean forbric$loadedFromDisk;

    @Override
    public EntitySpawnReason spawnReason() {
        return this.forbric$spawnReason;
    }

    @Override
    public boolean isLoadedFromDisk() {
        return this.forbric$loadedFromDisk;
    }

    @Override
    public void forbric$mark(EntitySpawnReason reason, boolean loadedFromDisk) {
        if (reason != null) {
            this.forbric$spawnReason = reason;
        }

        this.forbric$loadedFromDisk = loadedFromDisk;
    }

    @Inject(method = "load", at = @At("TAIL"))
    private void forbric$markLoadedFromDisk(CallbackInfo ci) {
        this.forbric$loadedFromDisk = true;
    }
}