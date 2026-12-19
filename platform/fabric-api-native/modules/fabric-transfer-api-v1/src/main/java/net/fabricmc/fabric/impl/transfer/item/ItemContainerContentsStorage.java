package net.fabricmc.fabric.impl.transfer.item;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.base.CombinedSlottedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.component.ItemContainerContents;

public class ItemContainerContentsStorage extends CombinedSlottedStorage<ItemVariant, SingleSlotStorage<ItemVariant>> {
   final ContainerItemContext ctx;
   private final Item originalItem;

   public ItemContainerContentsStorage(ContainerItemContext ctx, int slots) {
      super(Collections.emptyList());
      this.ctx = ctx;
      this.originalItem = ctx.getItemVariant().getItem();
      List<ItemContainerContentsStorage.ContainerSlotWrapper> backingList = new ArrayList<>(slots);

      for (int i = 0; i < slots; i++) {
         backingList.add(new ItemContainerContentsStorage.ContainerSlotWrapper(i));
      }

      this.parts = Collections.unmodifiableList(backingList);
   }

   ItemContainerContents container() {
      return (ItemContainerContents)this.ctx.getItemVariant().getComponents().getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
   }


   private boolean isStillValid() {
      return this.ctx.getItemVariant().getItem() == this.originalItem;
   }

   private class ContainerSlotWrapper implements SingleSlotStorage<ItemVariant> {
      final int slot;

      ContainerSlotWrapper(int slot) {
         this.slot = slot;
      }

      private ItemStack getStack() {
         // ItemContainerContents.items is private; getSlots()/getStackInSlot(int) are public and are
         // exactly items.size() and items.get(index).map(ItemStackTemplate::create).orElse(EMPTY).
         ItemContainerContents contents = ItemContainerContentsStorage.this.container();
         return contents.getSlots() <= this.slot ? ItemStack.EMPTY : contents.getStackInSlot(this.slot);
      }

      protected boolean setStack(ItemStack stack, TransactionContext transaction) {
         List<ItemStack> stacks = ItemContainerContentsStorage.this.container().allItemsCopyStream().collect(Collectors.toList());

         while (stacks.size() <= this.slot) {
            stacks.add(ItemStack.EMPTY);
         }

         stacks.set(this.slot, stack);
         ContainerItemContext ctx = ItemContainerContentsStorage.this.ctx;
         ItemVariant newVariant = ctx.getItemVariant()
            .withComponents(DataComponentPatch.builder().set(DataComponents.CONTAINER, ItemContainerContents.fromItems(stacks)).build());
         return ctx.exchange(newVariant, 1L, transaction) == 1L;
      }

      public long insert(ItemVariant insertedVariant, long maxAmount, TransactionContext transaction) {
         StoragePreconditions.notBlankNotNegative(insertedVariant, maxAmount);
         if (!ItemContainerContentsStorage.this.isStillValid()) {
            return 0L;
         }

         ItemStack currentStack = this.getStack();
         if ((insertedVariant.matches(currentStack) || currentStack.isEmpty()) && insertedVariant.getItem().canFitInsideContainerItems()) {
            int insertedAmount = (int)Math.min(maxAmount, this.getCapacity() - currentStack.getCount());
            if (insertedAmount > 0) {
               currentStack = this.getStack().copy();
               if (currentStack.isEmpty()) {
                  currentStack = insertedVariant.toStack(insertedAmount);
               } else {
                  currentStack.grow(insertedAmount);
               }

               if (!this.setStack(currentStack, transaction)) {
                  return 0L;
               }

               return insertedAmount;
            }
         }

         return 0L;
      }

      public long extract(ItemVariant variant, long maxAmount, TransactionContext transaction) {
         StoragePreconditions.notBlankNotNegative(variant, maxAmount);
         if (!ItemContainerContentsStorage.this.isStillValid()) {
            return 0L;
         }

         ItemStack currentStack = this.getStack();
         if (variant.matches(currentStack)) {
            int extracted = (int)Math.min(currentStack.getCount(), maxAmount);
            if (extracted > 0) {
               currentStack = this.getStack().copy();
               currentStack.shrink(extracted);
               if (!this.setStack(currentStack, transaction)) {
                  return 0L;
               }

               return extracted;
            }
         }

         return 0L;
      }

      @Override
      public boolean isResourceBlank() {
         return this.getStack().isEmpty();
      }

      public ItemVariant getResource() {
         return ItemVariant.of(this.getStack());
      }

      @Override
      public long getAmount() {
         return this.getStack().getCount();
      }

      @Override
      public long getCapacity() {
         return this.getStack().getMaxStackSize();
      }

      @Override
      public String toString() {
         return "ContainerSlotWrapper[%s#%d]".formatted(ItemContainerContentsStorage.this.ctx.getItemVariant(), this.slot);
      }
   }
}
