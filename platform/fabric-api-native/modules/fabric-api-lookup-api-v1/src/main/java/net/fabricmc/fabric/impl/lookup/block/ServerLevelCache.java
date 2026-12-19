package net.fabricmc.fabric.impl.lookup.block;

import net.minecraft.core.BlockPos;

// NOTE (Forbric): upstream's ServerLevelMixin makes net.minecraft.server.level.ServerLevel implement
// this interface. Forbric does not patch Minecraft, so NO host object implements it: an
// instanceof test is false and a cast throws ClassCastException - loudly and early, the same
// treatment EntityLoadData gets in fabric-lifecycle-events-v1 and
// FabricServerConfigurationPacketListenerImpl in fabric-networking-api-v1. It is kept because
// upstream publishes it in net.fabricmc.fabric.impl.lookup.block and a mod may reference the
// type; it is not kept as a working seam.
public interface ServerLevelCache {
   void fabric_registerCache(BlockPos var1, BlockApiCacheImpl<?, ?> var2);

   void fabric_invalidateCache(BlockPos var1);
}
