package net.fabricmc.fabric.api.transfer.v1.context;

import java.util.List;
import net.fabricmc.fabric.api.lookup.v1.item.ItemApiLookup;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.item.PlayerInventoryStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.impl.transfer.context.ConstantContainerItemContext;
import net.fabricmc.fabric.impl.transfer.context.CreativeInteractionContainerItemContext;
import net.fabricmc.fabric.impl.transfer.context.PlayerContainerItemContext;
import net.fabricmc.fabric.impl.transfer.context.SingleSlotContainerItemContext;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

public interface ContainerItemContext {
   static ContainerItemContext forPlayerInteraction(Player player, InteractionHand hand) {
      return player.hasInfiniteMaterials() ? forCreativeInteraction(player, player.getItemInHand(hand)) : ofPlayerHand(player, hand);
   }

   static ContainerItemContext forCreativeInteraction(Player player, ItemStack interactingStack) {
      return new CreativeInteractionContainerItemContext(ItemVariant.of(interactingStack), interactingStack.getCount(), player);
   }

   static ContainerItemContext ofPlayerHand(Player player, InteractionHand hand) {
      return new PlayerContainerItemContext(player, hand);
   }

   static ContainerItemContext ofPlayerCursor(Player player, AbstractContainerMenu menu) {
      return ofPlayerSlot(player, PlayerInventoryStorage.getCursorStorage(menu));
   }

   static ContainerItemContext ofPlayerSlot(Player player, SingleSlotStorage<ItemVariant> slot) {
      return new PlayerContainerItemContext(player, slot);
   }

   static ContainerItemContext ofSingleSlot(SingleSlotStorage<ItemVariant> slot) {
      return new SingleSlotContainerItemContext(slot);
   }

   static ContainerItemContext withConstant(ItemStack constantContent) {
      return withConstant(ItemVariant.of(constantContent), constantContent.getCount());
   }

   static ContainerItemContext withConstant(ItemVariant constantVariant, long constantAmount) {
      StoragePreconditions.notNegative(constantAmount);
      return new ConstantContainerItemContext(constantVariant, constantAmount);
   }

   default <A> A find(ItemApiLookup<A, ContainerItemContext> lookup) {
      return (A)(this.getItemVariant().isBlank() ? null : lookup.find(this.getItemVariant().toStack(), this));
   }

   default ItemVariant getItemVariant() {
      return this.getMainSlot().getResource();
   }

   default long getAmount() {
      if (this.getItemVariant().isBlank()) {
         throw new IllegalStateException("Amount may not be queried when the current item variant is blank.");
      } else {
         return this.getMainSlot().getAmount();
      }
   }

   default long insert(ItemVariant itemVariant, long maxAmount, TransactionContext transaction) {
      long mainInserted = this.getMainSlot().insert(itemVariant, maxAmount, transaction);
      long overflowInserted = this.insertOverflow(itemVariant, maxAmount - mainInserted, transaction);
      return mainInserted + overflowInserted;
   }

   default long extract(ItemVariant itemVariant, long maxAmount, TransactionContext transaction) {
      return this.getMainSlot().extract(itemVariant, maxAmount, transaction);
   }

   default long exchange(ItemVariant newVariant, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notBlankNotNegative(newVariant, maxAmount);

      try (Transaction nested = transaction.openNested()) {
         long extracted = this.extract(this.getItemVariant(), maxAmount, nested);
         if (this.insert(newVariant, extracted, nested) == extracted) {
            nested.commit();
            return extracted;
         }
      }

      return 0L;
   }

   SingleSlotStorage<ItemVariant> getMainSlot();

   long insertOverflow(ItemVariant var1, long var2, TransactionContext var4);

   List<SingleSlotStorage<ItemVariant>> getAdditionalSlots();
}
