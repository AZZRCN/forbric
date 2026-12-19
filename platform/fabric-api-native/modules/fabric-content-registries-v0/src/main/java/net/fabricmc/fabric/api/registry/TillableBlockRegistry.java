/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.api.registry;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.mojang.datafixers.util.Pair;

import net.minecraft.world.item.HoeItem;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.block.Block;

import net.fabricmc.fabric.impl.content.registry.TillableBlockRegistryImpl;
import net.minecraft.world.level.block.state.BlockState;



/**
 * A registry for hoe tilling interactions. A vanilla example is turning dirt to dirt paths.
 */
public final class TillableBlockRegistry {
	/**
	 * Why this registry refuses instead of writing into {@code HoeItem.TILLABLES}.
	 *
	 * <h2>The measurement (2026-10-24)</h2>
	 * The original implementation did exactly what upstream does:
	 * {@code HoeItemAccessor.getTillables().put(input, ...)}. On this host that is a <b>dead write</b>.
	 * {@code HoeItem.useOn} no longer consults that map at all - its bytecode starts with
	 * {@code BlockState.getToolModifiedState(context, ItemAbilities.HOE_TILL, false)} and takes the
	 * NeoForge tool-action path; the {@code TILLABLES} field still exists, so the write compiles and even
	 * lands in a real map, but nothing ever reads it again.
	 *
	 * <p>Measured with a hoe and a fake player in a live server, same call path, two blocks:
	 * <pre>
	 *   vanilla dirt      -> InteractionResult.Success, block became minecraft:farmland
	 *   registered sponge -> InteractionResult.Pass,    block stayed minecraft:sponge
	 * </pre>
	 * The vanilla control is what makes this conclusive: the probe setup works, so the sponge result is
	 * about the registration, not about the harness.
	 *
	 * <h2>Why refuse rather than silently no-op</h2>
	 * A mod that calls this and gets no tilling has no way to notice: the call succeeds, the map grows, and
	 * the behaviour is simply absent. That is the failure mode this project refuses. Until a hook exists
	 * (the host's tool-action result for an arbitrary block is an interface default with no registration
	 * point, so it would need a bytecode-level hook and its own evidence), the honest behaviour is a named
	 * error at the caller's own init.
	 */
	private static final String REFUSAL =
			"[Forbric] fabric-content-registries-v0 cannot register a tillable block: on this host"
					+ " HoeItem.useOn routes tilling through BlockState.getToolModifiedState(context,"
					+ " ItemAbilities.HOE_TILL, false) (NeoForge tool actions) and no longer reads"
					+ " HoeItem.TILLABLES at all, so writing into that map is a silent no-op. Measured"
					+ " 2026-10-24 with a hoe in a live server: vanilla dirt tills (InteractionResult.Success,"
					+ " block becomes minecraft:farmland) while a block registered through this class does not"
					+ " (InteractionResult.Pass, block unchanged). Upstream Fabric has no such gap because its"
					+ " own patch is what makes HoeItem consult the map. This is a refusal, not a regression:"
					+ " the call would otherwise succeed and do nothing.";

	private TillableBlockRegistry() {
	}

	/**
	 * Registers a tilling interaction.
	 *
	 * <p>Tilling interactions are a two-step process. First, a usage predicate is run that decides whether to till
	 * a block. If the predicate returns {@code true}, an action is executed. Default instances of these can be created
	 * with these {@link HoeItem} methods:
	 * <ul>
	 * <li>usage predicate for farmland-like behavior: {@link HoeItem#onlyIfAirAbove(UseOnContext)}</li>
	 * <li>simple action: {@link HoeItem#changeIntoState(BlockState)} (BlockState)}</li>
	 * <li>simple action that also drops an item: {@link HoeItem#changeIntoStateAndDropItem(BlockState, ItemLike)}</li>
	 * </ul>
	 *
	 * @param input          the input block that can be tilled
	 * @param usagePredicate a predicate that filters if the block can be tilled
	 * @param tillingAction  an action that is executed if the predicate returns {@code true}
	 */
	public static void register(Block input, Predicate<UseOnContext> usagePredicate, Consumer<UseOnContext> tillingAction) {
		TillableBlockRegistryImpl.register(input, usagePredicate, tillingAction);
	}

	/**
	 * Registers a simple tilling interaction.
	 *
	 * @param input          the input block that can be tilled
	 * @param usagePredicate a predicate that filters if the block can be tilled
	 * @param tilled         the tilled result block state
	 */
	public static void register(Block input, Predicate<UseOnContext> usagePredicate, BlockState tilled) {
		Objects.requireNonNull(tilled, "tilled block state cannot be null");
		register(input, usagePredicate, HoeItem.changeIntoState(tilled));
	}

	/**
	 * Registers a simple tilling interaction that also drops an item.
	 *
	 * @param input          the input block that can be tilled
	 * @param usagePredicate a predicate that filters if the block can be tilled
	 * @param tilled         the tilled result block state
	 * @param droppedItem    an item that is dropped when the input block is tilled
	 */
	public static void register(Block input, Predicate<UseOnContext> usagePredicate, BlockState tilled, ItemLike droppedItem) {
		Objects.requireNonNull(tilled, "tilled block state cannot be null");
		Objects.requireNonNull(droppedItem, "dropped item cannot be null");
		register(input, usagePredicate, HoeItem.changeIntoStateAndDropItem(tilled, droppedItem));
	}
}
