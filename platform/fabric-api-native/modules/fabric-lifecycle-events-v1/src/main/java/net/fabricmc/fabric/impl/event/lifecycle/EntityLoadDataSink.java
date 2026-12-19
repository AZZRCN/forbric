package net.fabricmc.fabric.impl.event.lifecycle;

import net.minecraft.world.entity.EntitySpawnReason;

/**
 * Internal write path for {@code EntityLoadData}, because the facts live in two different classes.
 *
 * <p>{@code spawnReason} is only known inside {@code EntityType.create(Level, EntitySpawnReason)}, while the
 * fields that hold it belong to {@code Entity} and are private there. A duck interface keeps the write on the
 * entity without widening the public API or making the fields visible to other mods.
 */
public interface EntityLoadDataSink {
    void forbric$mark(EntitySpawnReason reason, boolean loadedFromDisk);
}