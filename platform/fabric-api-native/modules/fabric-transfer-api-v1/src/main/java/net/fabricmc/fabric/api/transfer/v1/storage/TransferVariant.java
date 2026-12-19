package net.fabricmc.fabric.api.transfer.v1.storage;

import java.util.Objects;
import net.minecraft.core.TypedInstance;
import net.minecraft.core.component.DataComponentHolder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;

public interface TransferVariant<O> extends DataComponentHolder, TypedInstance<O> {
   boolean isBlank();

   O getObject();

   DataComponentPatch getComponentsPatch();

   DataComponentMap getComponents();

   default boolean hasComponents() {
      return !this.getComponentsPatch().isEmpty();
   }

   default boolean componentsMatch(DataComponentPatch other) {
      return Objects.equals(this.getComponentsPatch(), other);
   }

   default boolean isOf(O object) {
      return this.getObject() == object;
   }

   default TransferVariant<O> withComponents(DataComponentPatch patch) {
      throw new UnsupportedOperationException("withComponents is not supported by this TransferVariant");
   }
}
