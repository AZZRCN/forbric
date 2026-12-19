package net.fabricmc.fabric.api.transfer.v1.storage.base;

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.StringJoiner;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageView;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;

public class CombinedStorage<T, S extends Storage<T>> implements Storage<T> {
   public List<S> parts;

   public CombinedStorage(List<S> parts) {
      this.parts = parts;
   }

   @Override
   public boolean supportsInsertion() {
      for (S part : this.parts) {
         if (part.supportsInsertion()) {
            return true;
         }
      }

      return false;
   }

   @Override
   public long insert(T resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notNegative(maxAmount);
      long amount = 0L;

      for (S part : this.parts) {
         amount += part.insert(resource, maxAmount - amount, transaction);
         if (amount == maxAmount) {
            break;
         }
      }

      return amount;
   }

   @Override
   public boolean supportsExtraction() {
      for (S part : this.parts) {
         if (part.supportsExtraction()) {
            return true;
         }
      }

      return false;
   }

   @Override
   public long extract(T resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notNegative(maxAmount);
      long amount = 0L;

      for (S part : this.parts) {
         amount += part.extract(resource, maxAmount - amount, transaction);
         if (amount == maxAmount) {
            break;
         }
      }

      return amount;
   }

   @Override
   public Iterator<StorageView<T>> iterator() {
      return new CombinedStorage.CombinedIterator();
   }

   @Override
   public String toString() {
      StringJoiner partNames = new StringJoiner(", ");

      for (S part : this.parts) {
         partNames.add(part.toString());
      }

      return "CombinedStorage[" + partNames + "]";
   }

   private class CombinedIterator implements Iterator<StorageView<T>> {
      final Iterator<S> partIterator = CombinedStorage.this.parts.iterator();
      Iterator<? extends StorageView<T>> currentPartIterator = null;

      CombinedIterator() {
         this.advanceCurrentPartIterator();
      }

      @Override
      public boolean hasNext() {
         return this.currentPartIterator != null && this.currentPartIterator.hasNext();
      }

      public StorageView<T> next() {
         if (!this.hasNext()) {
            throw new NoSuchElementException();
         }

         StorageView<T> returned = (StorageView<T>)this.currentPartIterator.next();
         if (!this.currentPartIterator.hasNext()) {
            this.advanceCurrentPartIterator();
         }

         return returned;
      }

      private void advanceCurrentPartIterator() {
         while (this.partIterator.hasNext()) {
            this.currentPartIterator = this.partIterator.next().iterator();
            if (!this.currentPartIterator.hasNext()) {
               continue;
            }
            break;
         }
      }
   }
}
