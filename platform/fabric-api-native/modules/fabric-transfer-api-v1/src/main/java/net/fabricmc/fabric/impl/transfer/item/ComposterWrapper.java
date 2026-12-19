package net.fabricmc.fabric.impl.transfer.item;

import com.google.common.collect.MapMaker;
import java.util.Map;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.StoragePreconditions;
import net.fabricmc.fabric.api.transfer.v1.storage.base.ExtractionOnlyStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.InsertionOnlyStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.api.transfer.v1.transaction.base.SnapshotParticipant;
import net.fabricmc.fabric.impl.transfer.DebugMessages;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.state.BlockState;

public class ComposterWrapper extends SnapshotParticipant<Float> {
   private static final Map<ComposterWrapper.LevelLocation, ComposterWrapper> COMPOSTERS = new MapMaker().concurrencyLevel(1).weakValues().makeMap();
   private static final float DO_NOTHING = 0.0F;
   private static final float EXTRACT_BONEMEAL = -1.0F;
   private final ComposterWrapper.LevelLocation location;
   private Float increaseProbability = 0.0F;
   private final ComposterWrapper.TopStorage upStorage = new ComposterWrapper.TopStorage();
   private final ComposterWrapper.BottomStorage downStorage = new ComposterWrapper.BottomStorage();

   public static Storage<ItemVariant> get(Level level, BlockPos pos, Direction direction) {
      if (direction != null && direction.getAxis().isVertical()) {
         ComposterWrapper.LevelLocation location = new ComposterWrapper.LevelLocation(level, pos.immutable());
         ComposterWrapper composterWrapper = COMPOSTERS.computeIfAbsent(location, ComposterWrapper::new);
         return direction == Direction.UP ? composterWrapper.upStorage : composterWrapper.downStorage;
      } else {
         return null;
      }
   }

   private ComposterWrapper(ComposterWrapper.LevelLocation location) {
      this.location = location;
   }

   protected Float createSnapshot() {
      return this.increaseProbability;
   }

   protected void readSnapshot(Float snapshot) {
      this.increaseProbability = snapshot;
   }

   @Override
   protected void onFinalCommit() {
      if (this.increaseProbability == -1.0F) {
         this.location.setBlockState((BlockState)this.location.getBlockState().setValue(ComposterBlock.LEVEL, 0));
         this.location.level.playSound(null, this.location.pos, SoundEvents.COMPOSTER_EMPTY, SoundSource.BLOCKS, 1.0F, 1.0F);
      } else if (this.increaseProbability > 0.0F) {
         BlockState state = this.location.getBlockState();
         boolean increaseSuccessful = (Integer)state.getValue(ComposterBlock.LEVEL) == 0
            || this.location.level.getRandom().nextDouble() < this.increaseProbability.floatValue();
         if (increaseSuccessful) {
            int newLevel = (Integer)state.getValue(ComposterBlock.LEVEL) + 1;
            BlockState newState = (BlockState)state.setValue(ComposterBlock.LEVEL, newLevel);
            this.location.setBlockState(newState);
            if (newLevel == 7) {
               this.location.level.scheduleTick(this.location.pos, state.getBlock(), 20);
            }
         }

         this.location.level.levelEvent(1500, this.location.pos, increaseSuccessful ? 1 : 0);
      }

      this.increaseProbability = 0.0F;
   }

   private class BottomStorage implements ExtractionOnlyStorage<ItemVariant>, SingleSlotStorage<ItemVariant> {
      private static final ItemVariant BONE_MEAL = ItemVariant.of(Items.BONE_MEAL);

      private BottomStorage() {
      }

      private boolean hasBoneMeal() {
         return ComposterWrapper.this.increaseProbability == 0.0F
            && (Integer)ComposterWrapper.this.location.getBlockState().getValue(ComposterBlock.LEVEL) == 8;
      }

      public long extract(ItemVariant resource, long maxAmount, TransactionContext transaction) {
         StoragePreconditions.notBlankNotNegative(resource, maxAmount);
         if (maxAmount < 1L) {
            return 0L;
         }

         if (!BONE_MEAL.equals(resource)) {
            return 0L;
         }

         if (!this.hasBoneMeal()) {
            return 0L;
         }

         ComposterWrapper.this.updateSnapshots(transaction);
         ComposterWrapper.this.increaseProbability = -1.0F;
         return 1L;
      }

      @Override
      public boolean isResourceBlank() {
         return this.getResource().isBlank();
      }

      public ItemVariant getResource() {
         return BONE_MEAL;
      }

      @Override
      public long getAmount() {
         return this.hasBoneMeal() ? 1L : 0L;
      }

      @Override
      public long getCapacity() {
         return 1L;
      }

      @Override
      public String toString() {
         return "ComposterWrapper[" + ComposterWrapper.this.location + "/bottom]";
      }
   }

   private record LevelLocation(Level level, BlockPos pos) {
      private LevelLocation {
      }

      private BlockState getBlockState() {
         return this.level.getBlockState(this.pos);
      }

      private void setBlockState(BlockState state) {
         this.level.setBlockAndUpdate(this.pos, state);
      }

      @Override
      public String toString() {
         return DebugMessages.forGlobalPos(this.level, this.pos);
      }
   }

   private class TopStorage implements InsertionOnlyStorage<ItemVariant> {
      private TopStorage() {
      }

      public long insert(ItemVariant resource, long maxAmount, TransactionContext transaction) {
         StoragePreconditions.notBlankNotNegative(resource, maxAmount);
         if (maxAmount < 1L) {
            return 0L;
         }

         if (ComposterWrapper.this.increaseProbability != 0.0F) {
            return 0L;
         }

         if ((Integer)ComposterWrapper.this.location.getBlockState().getValue(ComposterBlock.LEVEL) >= 7) {
            return 0L;
         }

         float insertedIncreaseProbability = ComposterBlock.COMPOSTABLES.getFloat(resource.getItem());
         if (insertedIncreaseProbability <= 0.0F) {
            return 0L;
         }

         ComposterWrapper.this.updateSnapshots(transaction);
         ComposterWrapper.this.increaseProbability = insertedIncreaseProbability;
         return 1L;
      }

      @Override
      public String toString() {
         return "ComposterWrapper[" + ComposterWrapper.this.location + "/top]";
      }
   }
}
