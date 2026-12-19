package net.fabricmc.fabric.api.transfer.v1.item;

import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.impl.transfer.item.CursorSlotWrapper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;

public interface PlayerInventoryStorage extends ContainerStorage {
   static PlayerInventoryStorage of(Player player) {
      return of(player.getInventory());
   }

   static PlayerInventoryStorage of(Inventory playerInventory) {
      return (PlayerInventoryStorage)ContainerStorage.of(playerInventory, null);
   }

   static SingleSlotStorage<ItemVariant> getCursorStorage(AbstractContainerMenu menu) {
      return CursorSlotWrapper.get(menu);
   }

   long insert(ItemVariant var1, long var2, TransactionContext var4);

   default void offerOrDrop(ItemVariant variant, long amount, TransactionContext transaction) {
      long offered = this.offer(variant, amount, transaction);
      this.drop(variant, amount - offered, transaction);
   }

   long offer(ItemVariant var1, long var2, TransactionContext var4);

   void drop(ItemVariant var1, long var2, boolean var4, boolean var5, TransactionContext var6);

   default void drop(ItemVariant variant, long amount, boolean retainOwnership, TransactionContext transaction) {
      this.drop(variant, amount, false, retainOwnership, transaction);
   }

   default void drop(ItemVariant variant, long amount, TransactionContext transaction) {
      this.drop(variant, amount, false, transaction);
   }

   SingleSlotStorage<ItemVariant> getHandSlot(InteractionHand var1);
}
