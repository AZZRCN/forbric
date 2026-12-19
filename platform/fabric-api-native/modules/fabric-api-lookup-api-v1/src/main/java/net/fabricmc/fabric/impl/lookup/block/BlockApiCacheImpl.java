package net.fabricmc.fabric.impl.lookup.block;

import net.fabricmc.fabric.api.lookup.v1.block.BlockApiCache;
import net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

public final class BlockApiCacheImpl<A, C> implements BlockApiCache<A, C> {
   private final BlockApiLookupImpl<A, C> lookup;
   private final ServerLevel level;
   private final BlockPos pos;
   private boolean blockEntityCacheValid = false;
   private BlockEntity cachedBlockEntity = null;
   private BlockState lastState = null;
   private BlockApiLookup.BlockApiProvider<A, C> cachedProvider = null;

   public BlockApiCacheImpl(BlockApiLookupImpl<A, C> lookup, ServerLevel level, BlockPos pos) {
      // Upstream registers this cache with the level through a ServerLevelCache mixin, so that
      // the level's block-entity load/unload events can invalidate it. NeoForge posts no
      // per-block-entity load or unload event, and fabric-lifecycle-events-v1 refuses all four
      // ServerBlockEntityEvents by name, so there is nothing to register with and nothing that
      // could call invalidate(). getBlockEntity() below therefore re-reads the level itself,
      // which is what makes this cache correct without those events. Only the memoisation of
      // the resolved provider survives; the block-entity fetch does not.
      this.lookup = lookup;
      this.level = level;
      this.pos = pos.immutable();
   }

   public void invalidate() {
      this.blockEntityCacheValid = false;
      this.cachedBlockEntity = null;
      this.lastState = null;
      this.cachedProvider = null;
   }

   @Override
   public A find(BlockState state, C context) {
      this.getBlockEntity();
      if (state == null) {
         if (this.cachedBlockEntity != null) {
            state = this.cachedBlockEntity.getBlockState();
         } else {
            state = this.level.getBlockState(this.pos);
         }
      }

      if (this.lastState != state) {
         this.cachedProvider = this.lookup.getProvider(state.getBlock());
         this.lastState = state;
      }

      A instance = null;
      if (this.cachedProvider != null) {
         instance = this.cachedProvider.find(this.level, this.pos, state, this.cachedBlockEntity, context);
      }

      if (instance != null) {
         return instance;
      }

      for (BlockApiLookup.BlockApiProvider<A, C> fallbackProvider : this.lookup.getFallbackProviders()) {
         instance = fallbackProvider.find(this.level, this.pos, state, this.cachedBlockEntity, context);
         if (instance != null) {
            return instance;
         }
      }

      return null;
   }

   @Override
   public BlockEntity getBlockEntity() {
      // Read the level EVERY time, then refresh the memoised instance when it changed.
      // Upstream reads the level only when its blockEntityCacheValid flag is clear, and clears
      // that flag from ServerBlockEntityEvents.BLOCK_ENTITY_LOAD/UNLOAD. Those four events are
      // refused by name in fabric-lifecycle-events-v1 because NeoForge posts no per-block-entity
      // load or unload event, so this cache must not trust a flag nothing can clear. The cost is
      // one level lookup per access; the benefit is that a stale block entity - which upstream
      // cannot return and this implementation must not either - is impossible by construction.
      BlockEntity current = this.level.getBlockEntity(this.pos);

      if (this.blockEntityCacheValid && current != this.cachedBlockEntity) {
         // The level now holds a different block entity at this position: drop everything the
         // old one produced, exactly as invalidate() would have.
         this.lastState = null;
         this.cachedProvider = null;
      }

      this.cachedBlockEntity = current;
      this.blockEntityCacheValid = true;
      return current;
   }

   public BlockApiLookupImpl<A, C> getLookup() {
      return this.lookup;
   }

   @Override
   public ServerLevel getLevel() {
      return this.level;
   }

   @Override
   public BlockPos getPos() {
      return this.pos;
   }

   // Upstream has a static initialiser here that registers the two ServerBlockEntityEvents
   // invalidators. It is deliberately absent: registering either of those events THROWS in
   // fabric-lifecycle-events-v1 (they are refused by name because NeoForge has no
   // block-entity load or unload event), so reproducing the block would make merely touching
   // this class a hard failure. The invalidation it performed is replaced by the re-reading
   // getBlockEntity() above, which is strictly stronger: it cannot return a stale entity.
}
