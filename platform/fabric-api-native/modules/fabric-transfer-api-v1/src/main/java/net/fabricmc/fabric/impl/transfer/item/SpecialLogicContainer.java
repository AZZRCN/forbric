package net.fabricmc.fabric.impl.transfer.item;

import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.minecraft.world.item.ItemStack;

public interface SpecialLogicContainer {
   void fabric_setSuppress(boolean var1);

   void fabric_onFinalCommit(int var1, ItemStack var2, ItemStack var3);

   default void fabric_onTransfer(int slot, TransactionContext transaction) {
   }
}
