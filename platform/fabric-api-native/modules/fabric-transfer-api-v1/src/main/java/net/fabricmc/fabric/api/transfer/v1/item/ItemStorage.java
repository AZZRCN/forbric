package net.fabricmc.fabric.api.transfer.v1.item;

import java.util.List;
import net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup;
import net.fabricmc.fabric.api.lookup.v1.item.ItemApiLookup;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.storage.SlottedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.CombinedSlottedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SidedStorageBlockEntity;
import net.fabricmc.fabric.impl.transfer.item.BundleContentsStorage;
import net.fabricmc.fabric.impl.transfer.item.ComposterWrapper;
import net.fabricmc.fabric.impl.transfer.item.ItemContainerContentsStorage;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.WorldlyContainerHolder;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

public final class ItemStorage {
   public static final BlockApiLookup<Storage<ItemVariant>, Direction> SIDED = BlockApiLookup.get(
      Identifier.fromNamespaceAndPath("fabric", "sided_item_storage"), Storage.asClass(), Direction.class
   );
   public static final ItemApiLookup<Storage<ItemVariant>, ContainerItemContext> ITEM = ItemApiLookup.get(
      Identifier.fromNamespaceAndPath("fabric", "item_storage"), Storage.asClass(), ContainerItemContext.class
   );

   private ItemStorage() {
   }

   static {
      SIDED.registerForBlocks((level, pos, state, blockEntity, direction) -> ComposterWrapper.get(level, pos, direction), new Block[]{Blocks.COMPOSTER});
      SIDED.registerFallback(
         (level, pos, state, blockEntity, direction) -> blockEntity instanceof SidedStorageBlockEntity sidedStorageBlockEntity
            ? sidedStorageBlockEntity.getItemStorage(direction)
            : null
      );
      SIDED.registerFallback((level, pos, state, blockEntity, direction) -> {
         Container containerToWrap = null;
         if (state.getBlock() instanceof WorldlyContainerHolder provider) {
            WorldlyContainer first = provider.getContainer(state, level, pos);
            WorldlyContainer second = provider.getContainer(state, level, pos);
            if (first == second && first != null) {
               return ContainerStorage.of(first, direction);
            }
         }

         if (blockEntity instanceof Container container) {
            if (blockEntity instanceof ChestBlockEntity && state.getBlock() instanceof ChestBlock chestBlock) {
               // Upstream splits a double chest through an @Accessor mixin into container1/container2 and
               // returns a CombinedSlottedStorage of the two. CompoundContainer's fields are private in
               // deployed 26.2, but the split is not observable: neither ChestBlockEntity nor
               // CompoundContainer implements WorldlyContainer (measured), so ContainerStorage.of(half,
               // direction) takes the unsided branch for both halves, and CompoundContainer.getItem(slot)
               // already concatenates container1 then container2 -- the same order CombinedSlottedStorage
               // would produce. This wrapper is therefore slot-for-slot identical to upstream's.
               containerToWrap = ChestBlock.getContainer(chestBlock, state, level, pos, true);
            } else {
               containerToWrap = container;
            }
         }

         return containerToWrap != null ? ContainerStorage.of(containerToWrap, direction) : null;
      });
      ITEM.registerForItems((itemStack, context) -> new ItemContainerContentsStorage(context, 27), new ItemLike[]{Items.SHULKER_BOX});
      Items.DYED_SHULKER_BOX
         .forEach(item -> ITEM.registerForItems((itemStack, context) -> new ItemContainerContentsStorage(context, 27), new ItemLike[]{item}));
      ITEM.registerForItems((itemStack, context) -> new BundleContentsStorage(context), new ItemLike[]{Items.BUNDLE});
      Items.DYED_BUNDLE.forEach(item -> ITEM.registerForItems((itemStack, context) -> new BundleContentsStorage(context), new ItemLike[]{item}));
   }
}
