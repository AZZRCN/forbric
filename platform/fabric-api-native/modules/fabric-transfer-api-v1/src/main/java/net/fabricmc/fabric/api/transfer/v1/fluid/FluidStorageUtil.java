package net.fabricmc.fabric.api.transfer.v1.fluid;

import java.util.Objects;
import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageView;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.fabricmc.fabric.impl.transfer.DebugMessages;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.material.Fluids;

public final class FluidStorageUtil {
   public static boolean interactWithFluidStorage(Storage<FluidVariant> storage, Player player, InteractionHand hand) {
      Storage<FluidVariant> handStorage = ContainerItemContext.forPlayerInteraction(player, hand).find(FluidStorage.ITEM);
      if (handStorage == null) {
         return false;
      }

      Item handItem = player.getItemInHand(hand).getItem();

      try {
         return moveWithSound(storage, handStorage, player, true, handItem) || moveWithSound(handStorage, storage, player, false, handItem);
      } catch (Exception e) {
         CrashReport report = CrashReport.forThrowable(e, "Interacting with fluid storage");
         report.addCategory("Interaction details")
            .setDetail("Player", () -> DebugMessages.forPlayer(player))
            .setDetail("Hand", hand)
            .setDetail("Hand item", handItem::toString)
            .setDetail("Fluid storage", () -> Objects.toString(storage, null));
         throw new ReportedException(report);
      }
   }

   private static boolean moveWithSound(Storage<FluidVariant> from, Storage<FluidVariant> to, Player player, boolean fill, Item handItem) {
      for (StorageView<FluidVariant> view : from) {
         if (!view.isResourceBlank()) {
            FluidVariant resource = view.getResource();

            long maxExtracted;
            try (Transaction extractionTestTransaction = Transaction.openOuter()) {
               maxExtracted = view.extract(resource, Long.MAX_VALUE, extractionTestTransaction);
               extractionTestTransaction.abort();
            }

            try (Transaction transferTransaction = Transaction.openOuter()) {
               long accepted = to.insert(resource, maxExtracted, transferTransaction);
               if (accepted > 0L && view.extract(resource, accepted, transferTransaction) == accepted) {
                  transferTransaction.commit();
                  SoundEvent sound = fill ? FluidVariantAttributes.getFillSound(resource) : FluidVariantAttributes.getEmptySound(resource);
                  if (resource.isOf(Fluids.WATER)) {
                     if (fill && handItem == Items.GLASS_BOTTLE) {
                        sound = SoundEvents.BOTTLE_FILL;
                     }

                     if (!fill && handItem == Items.POTION) {
                        sound = SoundEvents.BOTTLE_EMPTY;
                     }
                  }

                  player.level().playSound(player, player.getX(), player.getEyeY(), player.getZ(), sound, SoundSource.PLAYERS, 1.0F, 1.0F);
                  return true;
               }
            }
         }
      }

      return false;
   }

   private FluidStorageUtil() {
   }
}
