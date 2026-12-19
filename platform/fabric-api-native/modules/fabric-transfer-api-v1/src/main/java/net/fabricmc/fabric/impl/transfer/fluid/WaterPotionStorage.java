package net.fabricmc.fabric.impl.transfer.fluid;

import net.fabricmc.fabric.api.transfer.v1.context.ContainerItemContext;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.base.ExtractionOnlyStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.material.Fluids;

public class WaterPotionStorage implements ExtractionOnlyStorage<FluidVariant>, SingleSlotStorage<FluidVariant> {
   private static final FluidVariant CONTAINED_FLUID = FluidVariant.of(Fluids.WATER);
   private static final long CONTAINED_AMOUNT = 27000L;
   private final ContainerItemContext context;

   public static WaterPotionStorage find(ContainerItemContext context) {
      return isWaterPotion(context) ? new WaterPotionStorage(context) : null;
   }

   private static boolean isWaterPotion(ContainerItemContext context) {
      ItemVariant variant = context.getItemVariant();
      PotionContents potionContents = (PotionContents)variant.getComponents().getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY);
      return variant.isOf(Items.POTION) && potionContents.potion().orElse(null) == Potions.WATER;
   }

   private WaterPotionStorage(ContainerItemContext context) {
      this.context = context;
   }

   private boolean isWaterPotion() {
      return isWaterPotion(this.context);
   }

   private ItemVariant mapToGlassBottle() {
      ItemStack newStack = this.context.getItemVariant().toStack();
      newStack.set(DataComponents.POTION_CONTENTS, PotionContents.EMPTY);
      return ItemVariant.of(Items.GLASS_BOTTLE, newStack.getComponentsPatch());
   }

   public long extract(FluidVariant resource, long maxAmount, TransactionContext transaction) {
      StoragePreconditions.notBlankNotNegative(resource, maxAmount);
      if (!this.isWaterPotion()) {
         return 0L;
      } else {
         return resource.equals(CONTAINED_FLUID) && maxAmount >= 27000L && this.context.exchange(this.mapToGlassBottle(), 1L, transaction) == 1L ? 27000L : 0L;
      }
   }

   @Override
   public boolean isResourceBlank() {
      return this.getResource().isBlank();
   }

   public FluidVariant getResource() {
      return this.isWaterPotion() ? CONTAINED_FLUID : FluidVariant.blank();
   }

   @Override
   public long getAmount() {
      return this.isWaterPotion() ? 27000L : 0L;
   }

   @Override
   public long getCapacity() {
      return this.getAmount();
   }

   @Override
   public String toString() {
      return "WaterPotionStorage[" + this.context + "]";
   }
}
