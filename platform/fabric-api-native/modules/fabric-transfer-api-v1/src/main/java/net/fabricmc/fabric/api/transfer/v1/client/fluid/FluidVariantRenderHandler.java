package net.fabricmc.fabric.api.transfer.v1.client.fluid;

import java.util.List;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.FluidState;

public interface FluidVariantRenderHandler {
   default void appendTooltip(FluidVariant fluidVariant, List<Component> tooltip, TooltipFlag tooltipFlag) {
   }

   default int getColor(FluidVariant fluidVariant, BlockAndTintGetter level, BlockPos pos) {
      FluidState fluidState = fluidVariant.getFluid().defaultFluidState();
      FluidModel fluidModel = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(fluidState);
      if (fluidModel.tintSource() == null) {
         return -1;
      } else {
         return level != null && pos != null
            ? fluidModel.tintSource().colorInWorld(Blocks.AIR.defaultBlockState(), level, pos)
            : fluidModel.tintSource().color(Blocks.AIR.defaultBlockState());
      }
   }
}
