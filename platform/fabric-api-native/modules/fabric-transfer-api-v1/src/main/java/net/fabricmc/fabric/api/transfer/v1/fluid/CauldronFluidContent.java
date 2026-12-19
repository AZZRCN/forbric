package net.fabricmc.fabric.api.transfer.v1.fluid;

import java.util.Collection;
import net.fabricmc.fabric.api.lookup.v1.custom.ApiProviderMap;
import net.fabricmc.fabric.impl.transfer.fluid.CauldronStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public final class CauldronFluidContent {
   public final Block block;
   public final Fluid fluid;
   public final long amountPerLevel;
   public final int maxLevel;
   public final IntegerProperty levelProperty;
   private static final ApiProviderMap<Block, CauldronFluidContent> BLOCK_TO_CAULDRON = ApiProviderMap.create();
   private static final ApiProviderMap<Fluid, CauldronFluidContent> FLUID_TO_CAULDRON = ApiProviderMap.create();

   private CauldronFluidContent(Block block, Fluid fluid, long amountPerLevel, int maxLevel, IntegerProperty levelProperty) {
      this.block = block;
      this.fluid = fluid;
      this.amountPerLevel = amountPerLevel;
      this.maxLevel = maxLevel;
      this.levelProperty = levelProperty;
   }

   public static CauldronFluidContent getForBlock(Block block) {
      return (CauldronFluidContent)BLOCK_TO_CAULDRON.get(block);
   }

   public static CauldronFluidContent getForFluid(Fluid fluid) {
      return (CauldronFluidContent)FLUID_TO_CAULDRON.get(fluid);
   }

   public static synchronized CauldronFluidContent registerCauldron(Block block, Fluid fluid, long amountPerLevel, IntegerProperty levelProperty) {
      CauldronFluidContent existingBlockData = (CauldronFluidContent)BLOCK_TO_CAULDRON.get(block);
      if (existingBlockData != null) {
         return existingBlockData;
      }

      if (FLUID_TO_CAULDRON.get(fluid) != null) {
         throw new IllegalArgumentException("Fluid already has a mapping for a different block.");
      }

      CauldronFluidContent data;
      if (levelProperty == null) {
         data = new CauldronFluidContent(block, fluid, amountPerLevel, 1, null);
      } else {
         Collection<Integer> levels = levelProperty.getPossibleValues();
         if (levels.size() == 0) {
            throw new RuntimeException("Cauldron should have at least one possible level.");
         }

         int minLevel = Integer.MAX_VALUE;
         int maxLevel = 0;

         for (int level : levels) {
            minLevel = Math.min(minLevel, level);
            maxLevel = Math.max(maxLevel, level);
         }

         if (minLevel != 1 || maxLevel < 1) {
            throw new IllegalStateException("Minimum level should be 1, and maximum level should be >= 1.");
         }

         data = new CauldronFluidContent(block, fluid, amountPerLevel, maxLevel, levelProperty);
      }

      BLOCK_TO_CAULDRON.putIfAbsent(block, data);
      FLUID_TO_CAULDRON.putIfAbsent(fluid, data);
      FluidStorage.SIDED.registerForBlocks((levelx, pos, state, be, context) -> CauldronStorage.get(levelx, pos), new Block[]{block});
      return data;
   }

   public int currentLevel(BlockState state) {
      if (this.fluid == Fluids.EMPTY) {
         return 0;
      } else {
         return this.levelProperty == null ? 1 : (Integer)state.getValue(this.levelProperty);
      }
   }

   static {
      registerCauldron(Blocks.CAULDRON, Fluids.EMPTY, 81000L, null);
      registerCauldron(Blocks.WATER_CAULDRON, Fluids.WATER, 27000L, LayeredCauldronBlock.LEVEL);
      registerCauldron(Blocks.LAVA_CAULDRON, Fluids.LAVA, 81000L, null);
   }
}
