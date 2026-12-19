package net.fabricmc.fabric.impl.transfer.item;

import java.util.Objects;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.impl.transfer.TransferApiImpl;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

public class ItemVariantImpl implements ItemVariant {
   private final Item item;
   private final DataComponentPatch components;
   private final int hashCode;
   private volatile ItemStack cachedStack = null;

   public static ItemVariant of(Item item, DataComponentPatch components) {
      Objects.requireNonNull(item, "Item may not be null.");
      Objects.requireNonNull(components, "Components may not be null.");
      return new ItemVariantImpl(item, components);
   }

   public static ItemVariant of(Holder<Item> item, DataComponentPatch components) {
      return of((Item)item.value(), components);
   }

   public ItemVariantImpl(Item item, DataComponentPatch components) {
      this.item = item;
      this.components = components;
      this.hashCode = Objects.hash(item, components);
   }

   public Item getObject() {
      return this.item;
   }

   @Override
   public DataComponentPatch getComponentsPatch() {
      return this.components;
   }

   @Override
   public DataComponentMap getComponents() {
      return this.getCachedStack().getComponents();
   }

   @Override
   public ItemVariant withComponents(DataComponentPatch patch) {
      return of(this.item, TransferApiImpl.mergePatches(this.getComponentsPatch(), patch));
   }

   @Override
   public boolean isBlank() {
      return this.item == Items.AIR;
   }

   @Override
   public String toString() {
      return "ItemVariant{item=" + this.item + ", components=" + this.components + "}";
   }

   @Override
   public boolean equals(Object o) {
      if (this == o) {
         return true;
      } else if (o != null && this.getClass() == o.getClass()) {
         ItemVariantImpl ItemVariant = (ItemVariantImpl)o;
         return this.hashCode == ItemVariant.hashCode && this.item == ItemVariant.item && this.componentsMatch(ItemVariant.components);
      } else {
         return false;
      }
   }

   @Override
   public int hashCode() {
      return this.hashCode;
   }

   public ItemStack getCachedStack() {
      ItemStack ret = this.cachedStack;
      if (ret == null) {
         this.cachedStack = ret = this.toStack();
      }

      return ret;
   }

   public static int getMaxStackSize(ItemVariant variant) {
      return (Integer)variant.getComponents().getOrDefault(DataComponents.MAX_STACK_SIZE, variant.getItem().getDefaultMaxStackSize());
   }
}
