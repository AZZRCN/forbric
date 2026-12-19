package net.fabricmc.fabric.api.transfer.v1.transaction;

import net.fabricmc.fabric.impl.transfer.transaction.TransactionManagerImpl;

public interface Transaction extends AutoCloseable, TransactionContext {
   static Transaction openOuter() {
      return TransactionManagerImpl.MANAGERS.get().openOuter();
   }

   static boolean isOpen() {
      return getLifecycle() != Transaction.Lifecycle.NONE;
   }

   static Transaction.Lifecycle getLifecycle() {
      return TransactionManagerImpl.MANAGERS.get().getLifecycle();
   }

   static Transaction openNested(TransactionContext maybeParent) {
      return maybeParent == null ? openOuter() : maybeParent.openNested();
   }

   @Deprecated
   static TransactionContext getCurrentUnsafe() {
      return TransactionManagerImpl.MANAGERS.get().getCurrentUnsafe();
   }

   void abort();

   void commit();

   @Override
   void close();

   enum Lifecycle {
      NONE,
      OPEN,
      CLOSING,
      OUTER_CLOSING;

      Lifecycle() {
      }
   }
}
