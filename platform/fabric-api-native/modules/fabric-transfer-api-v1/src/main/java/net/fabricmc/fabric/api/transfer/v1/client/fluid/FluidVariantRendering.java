package net.fabricmc.fabric.api.transfer.v1.client.fluid;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.lookup.v1.custom.ApiProviderMap;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariantAttributes;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.TooltipFlag.Default;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public final class FluidVariantRendering {
   private static final ApiProviderMap<Fluid, FluidVariantRenderHandler> HANDLERS = ApiProviderMap.create();
   private static final FluidVariantRenderHandler DEFAULT_HANDLER = new FluidVariantRenderHandler() {};

   private FluidVariantRendering() {
   }

   public static void register(Fluid fluid, FluidVariantRenderHandler handler) {
      if (HANDLERS.putIfAbsent(fluid, handler) != null) {
         throw new IllegalArgumentException("Duplicate handler registration for fluid " + fluid);
      }
   }

   public static FluidVariantRenderHandler getHandler(Fluid fluid) {
      return (FluidVariantRenderHandler)HANDLERS.get(fluid);
   }

   public static FluidVariantRenderHandler getHandlerOrDefault(Fluid fluid) {
      FluidVariantRenderHandler handler = (FluidVariantRenderHandler)HANDLERS.get(fluid);
      return handler == null ? DEFAULT_HANDLER : handler;
   }

   public static List<Component> getTooltip(FluidVariant fluidVariant) {
      return getTooltip(fluidVariant, Minecraft.getInstance().options.advancedItemTooltips ? Default.ADVANCED : Default.NORMAL);
   }

   public static List<Component> getTooltip(FluidVariant fluidVariant, TooltipFlag flag) {
      List<Component> tooltip = new ArrayList<>();
      tooltip.add(FluidVariantAttributes.getName(fluidVariant));
      getHandlerOrDefault(fluidVariant.getFluid()).appendTooltip(fluidVariant, tooltip, flag);
      if (flag.isAdvanced()) {
         tooltip.add(Component.literal(BuiltInRegistries.FLUID.getKey(fluidVariant.getFluid()).toString()).withStyle(ChatFormatting.DARK_GRAY));
      }

      return tooltip;
   }

   public static int getColor(FluidVariant fluidVariant) {
      return getColor(fluidVariant, null, null);
   }

   public static int getColor(FluidVariant fluidVariant, BlockAndTintGetter view, BlockPos pos) {
      return getHandlerOrDefault(fluidVariant.getFluid()).getColor(fluidVariant, view, pos);
   }

   static {
      var waterRenderHandler = new FluidVariantRenderHandler() {
         @Override
         public int getColor(FluidVariant fluidVariant, BlockAndTintGetter level, BlockPos pos) {
            return level != null && pos != null ? FluidVariantRenderHandler.super.getColor(fluidVariant, level, pos) : -12618012;
         }
      };
      register(Fluids.WATER, waterRenderHandler);
      register(Fluids.FLOWING_WATER, waterRenderHandler);
   }
}
