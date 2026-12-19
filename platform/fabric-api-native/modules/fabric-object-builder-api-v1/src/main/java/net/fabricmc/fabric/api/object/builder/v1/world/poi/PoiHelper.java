/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 * Licensed under the Apache License, Version 2.0 - see LICENSE-fabric-object-builder-api-v1.
 */

package net.fabricmc.fabric.api.object.builder.v1.world.poi;

import java.util.Set;

import com.google.common.collect.ImmutableSet;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Registers a point-of-interest type - what a villager profession is bound to and what an iron golem
 * spawns from.
 *
 * <p>{@code PoiTypes.register} is private in the deployed game; this module's class tweaker widens it
 * with {@code accessible method net/minecraft/world/entity/ai/village/poi/PoiTypes register (...)}.
 * That directive is load-bearing at BOTH compile time and run time, which is why the module's
 * {@code module.json} declares {@code classTweakerCompile}.
 */
public final class PoiHelper {
	private PoiHelper() {
	}

	public static PoiType register(Identifier id, int ticketCount, int searchDistance, Block... blocks) {
		ImmutableSet.Builder<BlockState> builder = ImmutableSet.builder();

		for (Block block : blocks) {
			builder.addAll(block.getStateDefinition().getPossibleStates());
		}

		return register(id, ticketCount, searchDistance, builder.build());
	}

	public static PoiType register(Identifier id, int ticketCount, int searchDistance, Iterable<BlockState> blocks) {
		ImmutableSet.Builder<BlockState> builder = ImmutableSet.builder();
		return register(id, ticketCount, searchDistance, builder.addAll(blocks).build());
	}

	private static PoiType register(Identifier id, int ticketCount, int searchDistance, Set<BlockState> states) {
		return PoiTypes.register(BuiltInRegistries.POINT_OF_INTEREST_TYPE,
				ResourceKey.create(Registries.POINT_OF_INTEREST_TYPE, id), states, ticketCount, searchDistance);
	}
}
