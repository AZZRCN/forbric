package net.fabricmc.fabric.api.lookup.v1.item;

import net.fabricmc.fabric.impl.lookup.item.ItemApiLookupImpl;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ItemLike;

public interface ItemApiLookup<A, C> {
   static <A, C> ItemApiLookup<A, C> get(Identifier lookupId, Class<A> apiClass, Class<C> contextClass) {
      return ItemApiLookupImpl.get(lookupId, apiClass, contextClass);
   }

   A find(ItemStack var1, C var2);

   void registerSelf(ItemLike... var1);

   void registerForItems(ItemApiLookup.ItemApiProvider<A, C> var1, ItemLike... var2);

   void registerFallback(ItemApiLookup.ItemApiProvider<A, C> var1);

   Identifier getId();

   Class<A> apiClass();

   Class<C> contextClass();

   ItemApiLookup.ItemApiProvider<A, C> getProvider(Item var1);

   @FunctionalInterface
   interface ItemApiProvider<A, C> {
      A find(ItemStack var1, C var2);
   }
}
