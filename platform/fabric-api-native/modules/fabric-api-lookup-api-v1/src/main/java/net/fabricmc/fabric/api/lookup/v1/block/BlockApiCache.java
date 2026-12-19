package net.fabricmc.fabric.api.lookup.v1.block;

import java.util.Objects;
import net.fabricmc.fabric.impl.lookup.block.BlockApiCacheImpl;
import net.fabricmc.fabric.impl.lookup.block.BlockApiLookupImpl;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

public interface BlockApiCache<A, C> {
   default A find(C context) {
      return this.find(null, context);
   }

   A find(BlockState var1, C var2);

   BlockEntity getBlockEntity();

   BlockApiLookup<A, C> getLookup();

   ServerLevel getLevel();

   BlockPos getPos();

   static <A, C> BlockApiCache<A, C> create(BlockApiLookup<A, C> lookup, ServerLevel level, BlockPos pos) {
      Objects.requireNonNull(pos, "BlockPos may not be null.");
      Objects.requireNonNull(level, "ServerLevel may not be null.");
      if (!(lookup instanceof BlockApiLookupImpl)) {
         throw new IllegalArgumentException(
            "Cannot cache foreign implementation of BlockApiLookup. Use `BlockApiLookup#get(Identifier, Class<A>, Class<C>);` to get instances."
         );
      } else {
         return new BlockApiCacheImpl<>((BlockApiLookupImpl<A, C>)lookup, level, pos);
      }
   }
}
