package net.fabricmc.fabric.impl.transfer.item;

import com.mojang.serialization.DataResult;
import com.mojang.serialization.DataResult.Error;
import com.mojang.serialization.DataResult.Success;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageView;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.BundleContents.Mutable;
import org.apache.commons.lang3.math.Fraction;

public class BundleContentsStorage implements Storage<ItemVariant> {
   private final ContainerItemContext ctx;
   private final List<BundleContentsStorage.BundleSlotWrapper> slotCache = new ArrayList<>();
   private List<StorageView<ItemVariant>> slots = List.of();
   private final Item originalItem;

   public BundleContentsStorage(ContainerItemContext ctx) {
      this.ctx = ctx;
      this.originalItem = ctx.getItemVariant().getItem();
   }

   private boolean updateStack(DataComponentPatch patch, TransactionContext transaction) {
      ItemVariant newVariant = this.ctx.getItemVariant().withComponents(patch);
      return this.ctx.exchange(newVariant, 1L, transaction) > 0L;
   }

   public long insert(ItemVariant resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notBlankNotNegative(resource, maxAmount);
      if (!this.isStillValid()) {
         return 0L;
      }

      if (maxAmount > 2147483647L) {
         maxAmount = 2147483647L;
      }

      ItemStack stack = resource.toStack((int)maxAmount);
      if (!BundleContents.canItemBeInBundle(stack)) {
         return 0L;
      }

      Mutable builder = new Mutable(this.bundleContents());
      int inserted = builder.tryInsert(stack);
      if (inserted == 0) {
         return 0L;
      }

      DataComponentPatch changes = DataComponentPatch.builder().set(DataComponents.BUNDLE_CONTENTS, builder.toImmutable()).build();
      return !this.updateStack(changes, transaction) ? 0L : inserted;
   }

   public long extract(ItemVariant resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notNegative(maxAmount);
      if (!this.isStillValid()) {
         return 0L;
      }

      this.updateSlotsIfNeeded();
      long amount = 0L;

      for (StorageView<ItemVariant> slot : this.slots) {
         amount += slot.extract(resource, maxAmount - amount, transaction);
         if (amount == maxAmount) {
            break;
         }
      }

      return amount;
   }

   @Override
   public Iterator<StorageView<ItemVariant>> iterator() {
      this.updateSlotsIfNeeded();
      return this.slots.iterator();
   }

   private boolean isStillValid() {
      return this.ctx.getItemVariant().getItem() == this.originalItem;
   }

   private void updateSlotsIfNeeded() {
      int bundleSize = this.bundleContents().size();
      if (this.slots.size() != bundleSize) {
         while (bundleSize > this.slotCache.size()) {
            this.slotCache.add(new BundleContentsStorage.BundleSlotWrapper(this.slotCache.size()));
         }

         this.slots = Collections.unmodifiableList(this.slotCache.subList(0, bundleSize));
      }
   }

   BundleContents bundleContents() {
      return (BundleContents)this.ctx.getItemVariant().getComponents().getOrDefault(DataComponents.BUNDLE_CONTENTS, BundleContents.EMPTY);
   }

   private class BundleSlotWrapper implements StorageView<ItemVariant> {
      private final int index;

      private BundleSlotWrapper(int index) {
         this.index = index;
      }

      private ItemStack getStack() {
         return BundleContentsStorage.this.bundleContents().size() <= this.index
            ? ItemStack.EMPTY
            : ((ItemStackTemplate)BundleContentsStorage.this.bundleContents().items().get(this.index)).create();
      }

      public long extract(ItemVariant resource, long maxAmount, TransactionContext transaction) {
         StoragePreconditions.notNegative(maxAmount);
         if (!BundleContentsStorage.this.isStillValid()) {
            return 0L;
         }

         if (BundleContentsStorage.this.bundleContents().size() <= this.index) {
            return 0L;
         }

         if (!resource.matches(this.getStack())) {
            return 0L;
         }

         ArrayList<ItemStackTemplate> stacksCopy = new ArrayList<>(BundleContentsStorage.this.bundleContents().items());
         ItemStackTemplate toSrink = stacksCopy.get(this.index);
         int extracted = (int)Math.min(toSrink.count(), maxAmount);
         if (toSrink.count() - extracted <= 1) {
            stacksCopy.remove(this.index);
         } else {
            stacksCopy.set(this.index, new ItemStackTemplate(toSrink.item(), toSrink.count() - extracted, toSrink.components()));
         }

         DataComponentPatch changes = DataComponentPatch.builder().set(DataComponents.BUNDLE_CONTENTS, new BundleContents(stacksCopy)).build();
         return !BundleContentsStorage.this.updateStack(changes, transaction) ? 0L : extracted;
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
         Fraction remainingSpace = Fraction.ONE.subtract(getWeight(BundleContentsStorage.this.bundleContents().weight()));
         int extraAllowed = Math.max(remainingSpace.divideBy(getWeight(BundleWeight.getWeight(this.getStack()))).intValue(), 0);
         return this.getAmount() + extraAllowed;
      }

      private static Fraction getWeight(DataResult<Fraction> weight) {
         return switch (weight) {
            case Success<Fraction> success -> (Fraction)success.value();
            case Error<Fraction> ignored -> Fraction.ONE;
            default -> throw new MatchException(null, null);
         };
      }
   }
}
