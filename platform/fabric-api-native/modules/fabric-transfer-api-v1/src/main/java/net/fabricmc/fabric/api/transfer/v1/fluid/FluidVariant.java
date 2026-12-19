package net.fabricmc.fabric.api.transfer.v1.fluid;

import com.mojang.serialization.Codec;
import net.fabricmc.fabric.api.transfer.v1.storage.TransferVariant;
import net.fabricmc.fabric.impl.transfer.VariantCodecs;
import net.fabricmc.fabric.impl.transfer.fluid.FluidVariantImpl;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public interface FluidVariant extends TransferVariant<Fluid> {
   Codec<FluidVariant> CODEC = VariantCodecs.FLUID_CODEC;
   StreamCodec<RegistryFriendlyByteBuf, FluidVariant> PACKET_CODEC = VariantCodecs.FLUID_PACKET_CODEC;

   static FluidVariant blank() {
      return of(Fluids.EMPTY);
   }

   static FluidVariant of(Fluid fluid) {
      return of(fluid, DataComponentPatch.EMPTY);
   }

   static FluidVariant of(Fluid fluid, DataComponentPatch components) {
      return FluidVariantImpl.of(fluid, components);
   }

   default Fluid getFluid() {
      return this.getObject();
   }

   default Holder<Fluid> typeHolder() {
      return this.getFluid().builtInRegistryHolder();
   }

   FluidVariant withComponents(DataComponentPatch var1);
}
