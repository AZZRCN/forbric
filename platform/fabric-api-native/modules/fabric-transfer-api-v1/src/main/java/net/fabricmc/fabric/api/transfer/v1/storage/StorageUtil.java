package net.fabricmc.fabric.api.transfer.v1.storage;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.transfer.v1.storage.base.ResourceAmount;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.util.Mth;

public final class StorageUtil {
   private StorageUtil() {
   }

   public static <T> long move(
      Storage<T> from, Storage<T> to, Predicate<T> filter, long maxAmount, TransactionContext transaction
   ) {
      Objects.requireNonNull(filter, "Filter may not be null");
      if (from != null && to != null) {
         long totalMoved = 0L;

         try (Transaction iterationTransaction = Transaction.openNested(transaction)) {
            for (StorageView<T> view : from.nonEmptyViews()) {
               T resource = view.getResource();
               if (filter.test(resource)) {
                  long maxExtracted = simulateExtract(view, resource, maxAmount - totalMoved, iterationTransaction);

                  try (Transaction transferTransaction = iterationTransaction.openNested()) {
                     long accepted = to.insert(resource, maxExtracted, transferTransaction);
                     if (view.extract(resource, accepted, transferTransaction) == accepted) {
                        totalMoved += accepted;
                        transferTransaction.commit();
                     }
                  }

                  if (maxAmount == totalMoved) {
                     iterationTransaction.commit();
                     return totalMoved;
                  }
               }
            }

            iterationTransaction.commit();
            return totalMoved;
         } catch (Exception e) {
            CrashReport report = CrashReport.forThrowable(e, "Moving resources between storages");
            report.addCategory("Move details")
               .setDetail("Input storage", from::toString)
               .setDetail("Output storage", to::toString)
               .setDetail("Filter", filter::toString)
               .setDetail("Max amount", maxAmount)
               .setDetail("Transaction", transaction);
            throw new ReportedException(report);
         }
      } else {
         return 0L;
      }
   }

   public static <T> long simulateInsert(Storage<T> storage, T resource, long maxAmount, TransactionContext transaction) {
      try (Transaction simulateTransaction = Transaction.openNested(transaction)) {
         return storage.insert(resource, maxAmount, simulateTransaction);
      }
   }

   public static <T> long simulateExtract(Storage<T> storage, T resource, long maxAmount, TransactionContext transaction) {
      try (Transaction simulateTransaction = Transaction.openNested(transaction)) {
         return storage.extract(resource, maxAmount, simulateTransaction);
      }
   }

   public static <T> long simulateExtract(StorageView<T> storageView, T resource, long maxAmount, TransactionContext transaction) {
      try (Transaction simulateTransaction = Transaction.openNested(transaction)) {
         return storageView.extract(resource, maxAmount, simulateTransaction);
      }
   }

   public static <T, S extends Object & Storage<T> & StorageView<T>> long simulateExtract(
      S storage, T resource, long maxAmount, TransactionContext transaction
   ) {
      try (Transaction simulateTransaction = Transaction.openNested(transaction)) {
         return storage.extract(resource, maxAmount, simulateTransaction);
      }
   }

   public static <T> ResourceAmount<T> extractAny(Storage<T> storage, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notNegative(maxAmount);
      if (storage == null) {
         return null;
      }

      try {
         for (StorageView<T> view : storage.nonEmptyViews()) {
            T resource = view.getResource();
            long amount = view.extract(resource, maxAmount, transaction);
            if (amount > 0L) {
               return new ResourceAmount<>(resource, amount);
            }
         }

         return null;
      } catch (Exception e) {
         CrashReport report = CrashReport.forThrowable(e, "Extracting resources from storage");
         report.addCategory("Extraction details")
            .setDetail("Storage", storage::toString)
            .setDetail("Max amount", maxAmount)
            .setDetail("Transaction", transaction);
         throw new ReportedException(report);
      }
   }

   public static <T> long insertStacking(List<? extends SingleSlotStorage<T>> slots, T resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notNegative(maxAmount);
      long amount = 0L;

      try {
         for (SingleSlotStorage<T> slot : slots) {
            if (!slot.isResourceBlank()) {
               amount += slot.insert(resource, maxAmount - amount, transaction);
               if (amount == maxAmount) {
                  return amount;
               }
            }
         }

         for (SingleSlotStorage<T> slot : slots) {
            amount += slot.insert(resource, maxAmount - amount, transaction);
            if (amount == maxAmount) {
               return amount;
            }
         }

         return amount;
      } catch (Exception e) {
         CrashReport report = CrashReport.forThrowable(e, "Inserting resources into slots");
         report.addCategory("Slotted insertion details")
            .setDetail("Slots", () -> Objects.toString(slots, null))
            .setDetail("Resource", () -> Objects.toString(resource, null))
            .setDetail("Max amount", maxAmount)
            .setDetail("Transaction", transaction);
         throw new ReportedException(report);
      }
   }

   public static <T> long tryInsertStacking(Storage<T> storage, T resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notNegative(maxAmount);

      try {
         if (storage instanceof SlottedStorage<T> slottedStorage) {
            return insertStacking(slottedStorage.getSlots(), resource, maxAmount, transaction);
         } else {
            return storage != null ? storage.insert(resource, maxAmount, transaction) : 0L;
         }
      } catch (Exception e) {
         CrashReport report = CrashReport.forThrowable(e, "Inserting resources into a storage");
         report.addCategory("Insertion details")
            .setDetail("Storage", () -> Objects.toString(storage, null))
            .setDetail("Resource", () -> Objects.toString(resource, null))
            .setDetail("Max amount", maxAmount)
            .setDetail("Transaction", transaction);
         throw new ReportedException(report);
      }
   }

   public static <T> T findStoredResource(Storage<T> storage) {
      return findStoredResource(storage, r -> true);
   }

   public static <T> T findStoredResource(Storage<T> storage, Predicate<T> filter) {
      Objects.requireNonNull(filter, "Filter may not be null");
      if (storage == null) {
         return null;
      }

      for (StorageView<T> view : storage.nonEmptyViews()) {
         if (filter.test(view.getResource())) {
            return view.getResource();
         }
      }

      return null;
   }

   public static <T> T findExtractableResource(Storage<T> storage, TransactionContext transaction) {
      return findExtractableResource(storage, r -> true, transaction);
   }

   public static <T> T findExtractableResource(Storage<T> storage, Predicate<T> filter, TransactionContext transaction) {
      Objects.requireNonNull(filter, "Filter may not be null");
      if (storage == null) {
         return null;
      }

      try (Transaction nested = Transaction.openNested(transaction)) {
         for (StorageView<T> view : storage.nonEmptyViews()) {
            T resource = view.getResource();
            if (filter.test(resource) && view.extract(resource, Long.MAX_VALUE, nested) > 0L) {
               return resource;
            }
         }
      }

      return null;
   }

   public static <T> ResourceAmount<T> findExtractableContent(Storage<T> storage, TransactionContext transaction) {
      return findExtractableContent(storage, r -> true, transaction);
   }

   public static <T> ResourceAmount<T> findExtractableContent(
      Storage<T> storage, Predicate<T> filter, TransactionContext transaction
   ) {
      T extractableResource = findExtractableResource(storage, filter, transaction);
      if (extractableResource != null) {
         long extractableAmount = simulateExtract(storage, extractableResource, Long.MAX_VALUE, transaction);
         if (extractableAmount > 0L) {
            return new ResourceAmount<>(extractableResource, extractableAmount);
         }
      }

      return null;
   }

   public static <T> int getRedstoneSignal(Storage<T> storage) {
      if (storage == null) {
         return 0;
      }

      double fillPercentage = 0.0;
      int viewCount = 0;
      boolean hasNonEmptyView = false;

      for (StorageView<T> view : storage) {
         viewCount++;
         if (view.getAmount() > 0L) {
            fillPercentage += (double)view.getAmount() / view.getCapacity();
            hasNonEmptyView = true;
         }
      }

      return Mth.floor(fillPercentage / viewCount * 14.0) + (hasNonEmptyView ? 1 : 0);
   }
}
