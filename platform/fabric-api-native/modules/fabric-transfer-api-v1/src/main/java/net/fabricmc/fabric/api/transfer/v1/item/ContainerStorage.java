package net.fabricmc.fabric.api.transfer.v1.item;

import java.util.List;
import java.util.Objects;
import net.fabricmc.fabric.api.transfer.v1.storage.SlottedStorage;
import net.fabricmc.fabric.api.transfer.v1.storage.base.SingleSlotStorage;
import net.fabricmc.fabric.impl.transfer.item.ContainerStorageImpl;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;

public interface ContainerStorage extends SlottedStorage<ItemVariant> {
   static ContainerStorage of(Container container, Direction direction) {
      Objects.requireNonNull(container, "Null container is not supported.");
      return ContainerStorageImpl.of(container, direction);
   }

   @Override
   List<SingleSlotStorage<ItemVariant>> getSlots();

   @Override
   default int getSlotCount() {
      return this.getSlots().size();
   }

   @Override
   default SingleSlotStorage<ItemVariant> getSlot(int slot) {
      return this.getSlots().get(slot);
   }
}
