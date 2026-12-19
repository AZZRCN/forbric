package net.fabricmc.fabric.impl.transfer.item;

import java.util.Objects;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.item.base.SingleStackStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.impl.transfer.DebugMessages;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

class ContainerSlotWrapper extends SingleStackStorage {
   private final ContainerStorageImpl storage;
   final int slot;
   private final SpecialLogicContainer specialContainer;
   private ItemStack lastReleasedSnapshot = null;

   ContainerSlotWrapper(ContainerStorageImpl storage, int slot) {
      this.storage = storage;
      this.slot = slot;
      this.specialContainer = storage.container instanceof SpecialLogicContainer special ? special : null;
   }

   @Override
   protected ItemStack getStack() {
      return this.storage.container.getItem(this.slot);
   }

   @Override
   protected void setStack(ItemStack stack) {
      if (this.specialContainer == null) {
         this.storage.container.setItem(this.slot, stack);
      } else {
         this.specialContainer.fabric_setSuppress(true);

         try {
            this.storage.container.setItem(this.slot, stack);
         } finally {
            this.specialContainer.fabric_setSuppress(false);
         }
      }
   }

   @Override
   public long insert(ItemVariant insertedVariant, long maxAmount, TransactionContext transaction) {
      if (!this.canInsert(this.slot, ((ItemVariantImpl)insertedVariant).getCachedStack())) {
         return 0L;
      }

      long ret = super.insert(insertedVariant, maxAmount, transaction);
      if (this.specialContainer != null && ret > 0L) {
         this.specialContainer.fabric_onTransfer(this.slot, transaction);
      }

      return ret;
   }

   private boolean canInsert(int slot, ItemStack stack) {
      return this.storage.container instanceof ShulkerBoxBlockEntity shulker
         ? shulker.canPlaceItemThroughFace(slot, stack, null)
         : this.storage.container.canPlaceItem(slot, stack);
   }

   @Override
   public long extract(ItemVariant variant, long maxAmount, TransactionContext transaction) {
      long ret = super.extract(variant, maxAmount, transaction);
      if (this.specialContainer != null && ret > 0L) {
         this.specialContainer.fabric_onTransfer(this.slot, transaction);
      }

      return ret;
   }

   @Override
   public int getCapacity(ItemVariant variant) {
      if (this.storage.container instanceof AbstractFurnaceBlockEntity && this.slot == 1 && variant.isOf(Items.BUCKET)) {
         return 1;
      } else if (this.storage.container instanceof BrewingStandBlockEntity && this.slot < 3) {
         return 1;
      } else {
         return variant.isBlank() ? this.storage.container.getMaxStackSize() : this.storage.container.getMaxStackSize(variant.toStack());
      }
   }

   @Override
   public void updateSnapshots(TransactionContext transaction) {
      this.storage.setChangedParticipant.updateSnapshots(transaction);
      super.updateSnapshots(transaction);
      if (this.storage.container instanceof ChestBlockEntity chest && chest.getBlockState().getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
         BlockPos otherChestPos = chest.getBlockPos().relative(ChestBlock.getConnectedDirection(chest.getBlockState()));
         if (chest.getLevel().getBlockEntity(otherChestPos) instanceof ChestBlockEntity otherChest) {
            ((ContainerStorageImpl)ContainerStorageImpl.of(otherChest, null)).setChangedParticipant.updateSnapshots(transaction);
         }
      }
   }

   protected void releaseSnapshot(ItemStack snapshot) {
      this.lastReleasedSnapshot = snapshot;
   }

   @Override
   protected void onFinalCommit() {
      ItemStack original = this.lastReleasedSnapshot;
      ItemStack currentStack = this.getStack();
      if (this.storage.container instanceof SpecialLogicContainer specialLogicInv) {
         specialLogicInv.fabric_onFinalCommit(this.slot, original, currentStack);
      }

      if (!original.isEmpty() && original.getItem() == currentStack.getItem()) {
         if (!Objects.equals(original.getComponentsPatch(), currentStack.getComponentsPatch())) {
            for (DataComponentType<?> type : original.getComponents().keySet()) {
               original.set(type, null);
            }

            original.applyComponents(currentStack.getComponents());
         }

         original.setCount(currentStack.getCount());
         this.setStack(original);
      } else {
         original.setCount(0);
      }
   }

   @Override
   public String toString() {
      return "ContainerSlotWrapper[%s#%d]".formatted(DebugMessages.forInventory(this.storage.container), this.slot);
   }
}
