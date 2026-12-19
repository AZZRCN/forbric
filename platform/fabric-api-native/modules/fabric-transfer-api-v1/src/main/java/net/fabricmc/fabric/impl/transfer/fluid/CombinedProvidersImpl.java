package net.fabricmc.fabric.impl.transfer.fluid;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.lookup.v1.item.ItemApiLookup.ItemApiProvider;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidStorage;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.CombinedStorage;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ItemLike;

public class CombinedProvidersImpl {
   public CombinedProvidersImpl() {
   }

   public static Event<FluidStorage.CombinedItemApiProvider> createEvent(boolean invokeFallback) {
      return EventFactory.createArrayBacked(FluidStorage.CombinedItemApiProvider.class, listeners -> context -> {
         List<Storage<FluidVariant>> storages = new ArrayList<>();

         for (FluidStorage.CombinedItemApiProvider listener : listeners) {
            Storage<FluidVariant> found = listener.find(context);
            if (found != null) {
               storages.add(found);
            }
         }

         if (!storages.isEmpty() && invokeFallback) {
            Storage<FluidVariant> fallbackFound = ((FluidStorage.CombinedItemApiProvider)FluidStorage.GENERAL_COMBINED_PROVIDER.invoker()).find(context);
            if (fallbackFound != null) {
               storages.add(fallbackFound);
            }
         }

         return storages.isEmpty() ? null : new CombinedStorage<>(storages);
      });
   }

   public static Event<FluidStorage.CombinedItemApiProvider> getOrCreateItemEvent(Item item) {
      ItemApiProvider<Storage<FluidVariant>, ContainerItemContext> existingProvider = FluidStorage.ITEM.getProvider(item);
      if (existingProvider == null) {
         FluidStorage.ITEM.registerForItems(new CombinedProvidersImpl.Provider(), new ItemLike[]{item});
         existingProvider = FluidStorage.ITEM.getProvider(item);
      }

      if (existingProvider instanceof CombinedProvidersImpl.Provider registeredProvider) {
         return registeredProvider.event;
      } else {
         String errorMessage = String.format("An incompatible provider was already registered for item %s. Provider: %s.", item, existingProvider);
         throw new IllegalStateException(errorMessage);
      }
   }

   private static class Provider implements ItemApiProvider<Storage<FluidVariant>, ContainerItemContext> {
      private final Event<FluidStorage.CombinedItemApiProvider> event = CombinedProvidersImpl.createEvent(true);

      private Provider() {
      }

      public Storage<FluidVariant> find(ItemStack itemStack, ContainerItemContext context) {
         if (!context.getItemVariant().matches(itemStack)) {
            String errorMessage = String.format("Query stack %s and ContainerItemContext variant %s don't match.", itemStack, context.getItemVariant());
            throw new IllegalArgumentException(errorMessage);
         } else {
            return ((FluidStorage.CombinedItemApiProvider)this.event.invoker()).find(context);
         }
      }
   }
}
