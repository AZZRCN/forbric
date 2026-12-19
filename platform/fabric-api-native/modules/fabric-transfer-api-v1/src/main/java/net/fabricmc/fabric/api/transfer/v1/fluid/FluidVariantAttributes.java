package net.fabricmc.fabric.api.transfer.v1.fluid;

import java.util.Optional;
import net.fabricmc.fabric.api.lookup.v1.custom.ApiProviderMap;
import net.fabricmc.fabric.impl.transfer.TransferApiImpl;
import net.fabricmc.fabric.impl.transfer.TransferDivergences;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public final class FluidVariantAttributes {
   private static final ApiProviderMap<Fluid, FluidVariantAttributeHandler> HANDLERS = ApiProviderMap.create();
   private static final FluidVariantAttributeHandler DEFAULT_HANDLER = new FluidVariantAttributeHandler() {};
   private static volatile boolean coloredVanillaFluidNames = false;

   private FluidVariantAttributes() {
   }

   public static void register(Fluid fluid, FluidVariantAttributeHandler handler) {
      if (HANDLERS.putIfAbsent(fluid, handler) != null) {
         throw new IllegalArgumentException("Duplicate handler registration for fluid " + fluid);
      }

      // Upstream injects this handler's fill sound into Fluid.getPickupSound with a mixin.
      // There is no public hook at that point here, so a handler registered by a mod affects
      // getFillSound(...) below and NOT the sound a bucket makes. Reported once, by name.
      TransferDivergences.fluidAttributeHandlerRegistered(fluid);
   }

   public static void enableColoredVanillaFluidNames() {
      coloredVanillaFluidNames = true;
   }

   public static FluidVariantAttributeHandler getHandler(Fluid fluid) {
      return (FluidVariantAttributeHandler)HANDLERS.get(fluid);
   }

   public static FluidVariantAttributeHandler getHandlerOrDefault(Fluid fluid) {
      FluidVariantAttributeHandler handler = (FluidVariantAttributeHandler)HANDLERS.get(fluid);
      return handler == null ? DEFAULT_HANDLER : handler;
   }

   public static Component getName(FluidVariant variant) {
      return getHandlerOrDefault(variant.getFluid()).getName(variant);
   }

   public static SoundEvent getFillSound(FluidVariant variant) {
      return getHandlerOrDefault(variant.getFluid()).getFillSound(variant).or(() -> variant.getFluid().getPickupSound()).orElse(SoundEvents.BUCKET_FILL);
   }

   public static SoundEvent getEmptySound(FluidVariant variant) {
      return getHandlerOrDefault(variant.getFluid()).getEmptySound(variant).orElse(SoundEvents.BUCKET_EMPTY);
   }

   public static int getLuminance(FluidVariant variant) {
      int luminance = getHandlerOrDefault(variant.getFluid()).getLightEmission(variant);
      if (luminance >= 0 && luminance <= 15) {
         return luminance;
      }

      TransferApiImpl.LOGGER.warn("Broken FluidVariantAttributeHandler. Invalid luminance %d for fluid variant %s".formatted(luminance, variant));
      return DEFAULT_HANDLER.getLightEmission(variant);
   }

   public static int getTemperature(FluidVariant variant) {
      int temperature = getHandlerOrDefault(variant.getFluid()).getTemperature(variant);
      if (temperature < 0) {
         TransferApiImpl.LOGGER.warn("Broken FluidVariantAttributeHandler. Invalid temperature %d for fluid variant %s".formatted(temperature, variant));
         return DEFAULT_HANDLER.getTemperature(variant);
      } else {
         return temperature;
      }
   }

   public static int getViscosity(FluidVariant variant, Level level) {
      int viscosity = getHandlerOrDefault(variant.getFluid()).getViscosity(variant, level);
      if (viscosity <= 0) {
         TransferApiImpl.LOGGER.warn("Broken FluidVariantAttributeHandler. Invalid viscosity %d for fluid variant %s".formatted(viscosity, variant));
         return DEFAULT_HANDLER.getViscosity(variant, level);
      } else {
         return viscosity;
      }
   }

   public static boolean isLighterThanAir(FluidVariant variant) {
      return getHandlerOrDefault(variant.getFluid()).isLighterThanAir(variant);
   }

   static {
      register(
         Fluids.WATER,
         new FluidVariantAttributeHandler() {
            @Override
            public Component getName(FluidVariant fluidVariant) {
               return (Component)(FluidVariantAttributes.coloredVanillaFluidNames
                  ? Blocks.WATER.getName().setStyle(Style.EMPTY.withColor(ChatFormatting.BLUE))
                  : FluidVariantAttributeHandler.super.getName(fluidVariant));
            }

            @Override
            public Optional<SoundEvent> getEmptySound(FluidVariant variant) {
               return Optional.of(SoundEvents.BUCKET_EMPTY);
            }
         }
      );
      register(
         Fluids.LAVA,
         new FluidVariantAttributeHandler() {
            @Override
            public Component getName(FluidVariant fluidVariant) {
               return (Component)(FluidVariantAttributes.coloredVanillaFluidNames
                  ? Blocks.LAVA.getName().setStyle(Style.EMPTY.withColor(ChatFormatting.RED))
                  : FluidVariantAttributeHandler.super.getName(fluidVariant));
            }

            @Override
            public Optional<SoundEvent> getFillSound(FluidVariant variant) {
               return Optional.of(SoundEvents.BUCKET_FILL_LAVA);
            }

            @Override
            public Optional<SoundEvent> getEmptySound(FluidVariant variant) {
               return Optional.of(SoundEvents.BUCKET_EMPTY_LAVA);
            }

            @Override
            public int getTemperature(FluidVariant variant) {
               return 1300;
            }

            @Override
            public int getViscosity(FluidVariant variant, Level level) {
               return level != null && level.environmentAttributes().getDimensionValue(EnvironmentAttributes.FAST_LAVA) ? 2000 : 6000;
            }
         }
      );
   }
}
