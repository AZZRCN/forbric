package net.fabricmc.fabric.api.transfer.v1.fluid;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.lookup.v1.block.BlockApiLookup;
import net.fabricmc.fabric.api.lookup.v1.item.ItemApiLookup;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.fluid.base.EmptyItemFluidStorage;
import net.fabricmc.fabric.api.transfer.v1.fluid.base.FullItemFluidStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SidedStorageBlockEntity;
import net.fabricmc.fabric.impl.transfer.fluid.CombinedProvidersImpl;
import net.fabricmc.fabric.impl.transfer.fluid.EmptyBucketStorage;
import net.fabricmc.fabric.impl.transfer.fluid.WaterPotionStorage;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public final class FluidStorage {
   public static final BlockApiLookup<Storage<FluidVariant>, Direction> SIDED = BlockApiLookup.get(
      Identifier.fromNamespaceAndPath("fabric", "sided_fluid_storage"), Storage.asClass(), Direction.class
   );
   public static final ItemApiLookup<Storage<FluidVariant>, ContainerItemContext> ITEM = ItemApiLookup.get(
      Identifier.fromNamespaceAndPath("fabric", "fluid_storage"), Storage.asClass(), ContainerItemContext.class
   );
   public static final Event<FluidStorage.CombinedItemApiProvider> GENERAL_COMBINED_PROVIDER = CombinedProvidersImpl.createEvent(false);

   public static Event<FluidStorage.CombinedItemApiProvider> combinedItemApiProvider(Item item) {
      return CombinedProvidersImpl.getOrCreateItemEvent(item);
   }

   private FluidStorage() {
   }

   static {
      CauldronFluidContent.getForFluid(Fluids.WATER);
      SIDED.registerFallback(
         (level, pos, state, blockEntity, direction) -> blockEntity instanceof SidedStorageBlockEntity sidedStorageBlockEntity
            ? sidedStorageBlockEntity.getFluidStorage(direction)
            : null
      );
      ITEM.registerFallback((stack, context) -> ((FluidStorage.CombinedItemApiProvider)GENERAL_COMBINED_PROVIDER.invoker()).find(context));
      combinedItemApiProvider(Items.BUCKET).register(EmptyBucketStorage::new);
      GENERAL_COMBINED_PROVIDER.register((FluidStorage.CombinedItemApiProvider)context -> {
         if (context.getItemVariant().getItem() instanceof BucketItem bucketItem) {
            Fluid bucketFluid = bucketItem.getContent();
            if (bucketFluid != null && bucketFluid.getBucket() == bucketItem) {
               return new FullItemFluidStorage(context, Items.BUCKET, FluidVariant.of(bucketFluid), 81000L);
            }
         }

         return null;
      });
      combinedItemApiProvider(Items.GLASS_BOTTLE).register((FluidStorage.CombinedItemApiProvider)context -> new EmptyItemFluidStorage(context, emptyBottle -> {
         ItemStack newStack = emptyBottle.toStack();
         newStack.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.WATER));
         return ItemVariant.of(Items.POTION, newStack.getComponentsPatch());
      }, Fluids.WATER, 27000L));
      combinedItemApiProvider(Items.POTION).register(WaterPotionStorage::find);
   }

   @FunctionalInterface
   public interface CombinedItemApiProvider {
      Storage<FluidVariant> find(ContainerItemContext var1);
   }
}
