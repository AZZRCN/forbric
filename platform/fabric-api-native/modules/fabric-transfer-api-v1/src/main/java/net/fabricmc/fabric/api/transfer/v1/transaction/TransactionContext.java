package net.fabricmc.fabric.api.transfer.v1.transaction;


public interface TransactionContext {
   Transaction openNested();

   int nestingDepth();

   Transaction getOpenTransaction(int var1);

   void addCloseCallback(TransactionContext.CloseCallback var1);

   void addOuterCloseCallback(TransactionContext.OuterCloseCallback var1);

   @FunctionalInterface
   interface CloseCallback {
      void onClose(TransactionContext var1, TransactionContext.Result var2);
   }

   @FunctionalInterface
   interface OuterCloseCallback {
      void afterOuterClose(TransactionContext.Result var1);
   }

   enum Result {
      ABORTED,
      COMMITTED;

      Result() {
      }

      public boolean wasAborted() {
         return this == ABORTED;
      }

      public boolean wasCommitted() {
         return this == COMMITTED;
      }
   }
}
