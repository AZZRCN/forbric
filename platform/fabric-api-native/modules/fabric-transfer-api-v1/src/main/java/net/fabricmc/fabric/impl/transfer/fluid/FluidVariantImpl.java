package net.fabricmc.fabric.impl.transfer.fluid;

import java.util.Objects;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.impl.transfer.TransferApiImpl;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public class FluidVariantImpl implements FluidVariant {
   private final Fluid fluid;
   private final DataComponentPatch components;
   private final DataComponentMap componentMap;
   private final int hashCode;

   public static FluidVariant of(Fluid fluid, DataComponentPatch components) {
      Objects.requireNonNull(fluid, "Fluid may not be null.");
      Objects.requireNonNull(components, "Components may not be null.");
      if (!fluid.isSource(fluid.defaultFluidState()) && fluid != Fluids.EMPTY) {
         if (!(fluid instanceof FlowingFluid flowable)) {
            Identifier id = BuiltInRegistries.FLUID.getKey(fluid);
            throw new IllegalArgumentException("Cannot convert flowing fluid %s (%s) into a still fluid.".formatted(id, fluid));
         }

         fluid = flowable.getSource();
      }

      return new FluidVariantImpl(fluid, components);
   }

   public static FluidVariant of(Holder<Fluid> fluid, DataComponentPatch components) {
      return of((Fluid)fluid.value(), components);
   }

   public FluidVariantImpl(Fluid fluid, DataComponentPatch components) {
      this.fluid = fluid;
      this.components = components;
      this.componentMap = (DataComponentMap)(components == DataComponentPatch.EMPTY
         ? DataComponentMap.EMPTY
         : PatchedDataComponentMap.fromPatch(DataComponentMap.EMPTY, components));
      this.hashCode = Objects.hash(fluid, components);
   }

   @Override
   public boolean isBlank() {
      return this.fluid == Fluids.EMPTY;
   }

   public Fluid getObject() {
      return this.fluid;
   }

   @Override
   public DataComponentPatch getComponentsPatch() {
      return this.components;
   }

   @Override
   public DataComponentMap getComponents() {
      return this.componentMap;
   }

   @Override
   public FluidVariant withComponents(DataComponentPatch patch) {
      return of(this.fluid, TransferApiImpl.mergePatches(this.getComponentsPatch(), patch));
   }

   @Override
   public String toString() {
      return "FluidVariant{fluid=" + this.fluid + ", components=" + this.components + "}";
   }

   @Override
   public boolean equals(Object o) {
      if (this == o) {
         return true;
      } else if (o != null && this.getClass() == o.getClass()) {
         FluidVariantImpl fluidVariant = (FluidVariantImpl)o;
         return this.hashCode == fluidVariant.hashCode && this.fluid == fluidVariant.fluid && this.componentsMatch(fluidVariant.components);
      } else {
         return false;
      }
   }

   @Override
   public int hashCode() {
      return this.hashCode;
   }
}
