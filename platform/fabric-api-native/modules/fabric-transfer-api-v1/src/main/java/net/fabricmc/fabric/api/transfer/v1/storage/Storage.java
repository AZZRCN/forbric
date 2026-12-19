package net.fabricmc.fabric.api.transfer.v1.storage;

import com.google.common.collect.Iterators;
import java.util.Iterator;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.impl.transfer.TransferApiImpl;

public interface Storage<T> extends Iterable<StorageView<T>> {
   static <T> Storage<T> empty() {
      return TransferApiImpl.EMPTY_STORAGE;
   }

   default boolean supportsInsertion() {
      return true;
   }

   long insert(T var1, long var2, TransactionContext var4);

   default boolean supportsExtraction() {
      return true;
   }

   long extract(T var1, long var2, TransactionContext var4);

   @Override
   Iterator<StorageView<T>> iterator();

   default Iterator<StorageView<T>> nonEmptyIterator() {
      return Iterators.filter(this.iterator(), view -> view.getAmount() > 0L && !view.isResourceBlank());
   }

   default Iterable<StorageView<T>> nonEmptyViews() {
      return this::nonEmptyIterator;
   }

   default long getVersion() {
      if (Transaction.isOpen()) {
         throw new IllegalStateException("getVersion() may not be called during a transaction.");
      } else {
         return TransferApiImpl.version.getAndIncrement();
      }
   }

   @SuppressWarnings("unchecked")
   static <T> Class<Storage<T>> asClass() {
      return (Class<Storage<T>>) (Class<?>) Storage.class;
   }
}
