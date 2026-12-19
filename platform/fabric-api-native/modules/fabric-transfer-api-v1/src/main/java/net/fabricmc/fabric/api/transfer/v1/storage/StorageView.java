package net.fabricmc.fabric.api.transfer.v1.storage;

import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;

public interface StorageView<T> {
   long extract(T var1, long var2, TransactionContext var4);

   boolean isResourceBlank();

   T getResource();

   long getAmount();

   long getCapacity();

   default StorageView<T> getUnderlyingView() {
      return this;
   }
}
