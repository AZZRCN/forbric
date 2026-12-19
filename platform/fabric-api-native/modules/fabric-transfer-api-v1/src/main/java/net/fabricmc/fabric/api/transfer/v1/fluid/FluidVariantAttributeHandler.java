package net.fabricmc.fabric.api.transfer.v1.fluid;

import java.util.Optional;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

public interface FluidVariantAttributeHandler {
   default Component getName(FluidVariant fluidVariant) {
      Block fluidBlock = fluidVariant.getFluid().defaultFluidState().createLegacyBlock().getBlock();
      return !fluidVariant.isBlank() && fluidBlock == Blocks.AIR
         ? Component.translatable(Util.makeDescriptionId("block", BuiltInRegistries.FLUID.getKey(fluidVariant.getFluid())))
         : fluidBlock.getName();
   }

   default Optional<SoundEvent> getFillSound(FluidVariant variant) {
      return Optional.empty();
   }

   default Optional<SoundEvent> getEmptySound(FluidVariant variant) {
      return Optional.empty();
   }

   default int getLightEmission(FluidVariant variant) {
      return variant.getFluid().defaultFluidState().createLegacyBlock().getLightEmission();
   }

   default int getTemperature(FluidVariant variant) {
      return 300;
   }

   default int getViscosity(FluidVariant variant, Level level) {
      return 1000;
   }

   default boolean isLighterThanAir(FluidVariant variant) {
      return false;
   }
}
