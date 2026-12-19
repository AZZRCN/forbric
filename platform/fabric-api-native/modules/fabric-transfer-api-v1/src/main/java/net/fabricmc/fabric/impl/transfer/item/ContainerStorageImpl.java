package net.fabricmc.fabric.impl.transfer.item;

import com.google.common.collect.MapMaker;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.transfer.v1.item.ContainerStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.base.CombinedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.api.transfer.v1.transaction.base.SnapshotParticipant;
import net.fabricmc.fabric.impl.transfer.DebugMessages;
import net.fabricmc.fabric.impl.transfer.TransferDivergences;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.entity.player.Inventory;

public class ContainerStorageImpl extends CombinedStorage<ItemVariant, SingleSlotStorage<ItemVariant>> implements ContainerStorage {
   private static final Map<Container, ContainerStorageImpl> WRAPPERS = new MapMaker().weakValues().makeMap();
   final Container container;
   final List<ContainerSlotWrapper> backingList;
   final ContainerStorageImpl.SetChangedParticipant setChangedParticipant = new ContainerStorageImpl.SetChangedParticipant();

   public static ContainerStorage of(Container inventory, Direction direction) {
      TransferDivergences.containerWrapped(inventory);
      ContainerStorageImpl storage = WRAPPERS.computeIfAbsent(
         inventory, inv -> inv instanceof Inventory playerInventory ? new PlayerInventoryStorageImpl(playerInventory) : new ContainerStorageImpl(inv)
      );
      storage.resizeSlotList();
      return storage.getSidedWrapper(direction);
   }

   ContainerStorageImpl(Container container) {
      super(Collections.emptyList());
      this.container = container;
      this.backingList = new ArrayList<>();
   }

   @Override
   public List<SingleSlotStorage<ItemVariant>> getSlots() {
      return this.parts;
   }

   private void resizeSlotList() {
      int inventorySize = this.container.getContainerSize();
      if (inventorySize != this.parts.size()) {
         while (this.backingList.size() < inventorySize) {
            this.backingList.add(new ContainerSlotWrapper(this, this.backingList.size()));
         }

         this.parts = Collections.unmodifiableList(this.backingList.subList(0, inventorySize));
      }
   }

   private ContainerStorage getSidedWrapper(Direction direction) {
      return this.container instanceof WorldlyContainer && direction != null ? new SidedContainerStorageImpl(this, direction) : this;
   }

   @Override
   public String toString() {
      return "ContainerStorage[" + DebugMessages.forInventory(this.container) + "]";
   }

   class SetChangedParticipant extends SnapshotParticipant<Boolean> {
      SetChangedParticipant() {
      }

      protected Boolean createSnapshot() {
         return Boolean.TRUE;
      }

      protected void readSnapshot(Boolean snapshot) {
      }

      @Override
      protected void onFinalCommit() {
         ContainerStorageImpl.this.container.setChanged();
      }
   }
}
