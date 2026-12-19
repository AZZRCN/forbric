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

package net.fabricmc.fabric.impl.item;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import net.minecraft.core.component.DataComponentType;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.component.TooltipProvider;

import net.neoforged.neoforge.common.tooltip.TooltipAppender;
import net.neoforged.neoforge.common.tooltip.TooltipLocation;
import net.neoforged.neoforge.event.RegisterTooltipAppendersEvent;

/**
 * Fabric's component-tooltip ordering registry, re-expressed on top of the ordering registry the
 * deployed host already has.
 *
 * <p><b>Why this is not upstream's implementation.</b> Upstream keeps four lists and interleaves them
 * with the vanilla component order by injecting five times into
 * {@code ItemStack.addDetailsToTooltip}. On the deployed 26.2 jar that method is a four-line shell:
 * its body was moved to {@code addDetailsToTooltipComponents}, {@code addDetailsToTooltipTail} and
 * {@code ItemTooltipHandler}, and <b>{@code addDetailsToTooltipComponents} has zero callers</b> -
 * in the patched jar and in {@code neoforge-26.2.0.88-universal.jar} alike
 * (measured with {@code javap -p -c} plus a constant-pool scan of every class in both). Retargeting
 * upstream's five injectors onto it would be the exact silent failure of
 * {@code JE26.2-lifecycle-interface-map.md} section 7.1.14: a hook that resolves, applies, and is
 * never reached.
 *
 * <p>NeoForge 26.2 has the same registry, reached the same way:
 *
 * <pre>
 *   addFirst(type)          -&gt; a TooltipLocation.POST_CUSTOM appender
 *   addLast(type)           -&gt; a TooltipLocation.PRE_ITEM_INFO appender
 *   addBefore(anchor, type) -&gt; registerComponentAppenderBefore(type, anchor, appender)
 *   addAfter(anchor, type)  -&gt; registerComponentAppenderAfter(type, anchor, appender)
 * </pre>
 *
 * <p><b>When the two halves are joined.</b> The event is posted from
 * {@code ItemTooltipHandler.init()}, inside {@code GameData}'s registry freeze - after mod loading,
 * and therefore after the {@code main} entrypoint a Fabric mod registers from.
 * {@code ItemTooltipHandlerMixin} intercepts that one {@code ModLoader.postEvent} call and drains the
 * Fabric registry into the host's event object <em>before</em> the host reads it, which is the only
 * moment at which the host's graph is both mutable and final.
 *
 * <p>{@code addFirst} and {@code addLast} are answered at <b>call</b> time by one appender each, and
 * are therefore valid whenever they are called. {@code addBefore} and {@code addAfter} need the
 * host's graph, so a call that arrives after the drain <b>throws by name</b> rather than doing
 * nothing.
 */
public final class ItemComponentTooltipProviderRegistryImpl {

	private static final List<DataComponentType<? extends TooltipProvider>> FIRST = new CopyOnWriteArrayList<>();
	private static final List<DataComponentType<? extends TooltipProvider>> LAST = new CopyOnWriteArrayList<>();
	private static final Map<DataComponentType<?>, List<DataComponentType<? extends TooltipProvider>>> BEFORE = new LinkedHashMap<>();
	private static final Map<DataComponentType<?>, List<DataComponentType<? extends TooltipProvider>>> AFTER = new LinkedHashMap<>();

	private static volatile boolean hasModdedEntries;
	private static volatile boolean handedToHost;

	private static final TooltipAppender FIRST_APPENDER = ItemComponentTooltipProviderRegistryImpl::appendFirst;
	private static final TooltipAppender LAST_APPENDER = ItemComponentTooltipProviderRegistryImpl::appendLast;

	private ItemComponentTooltipProviderRegistryImpl() {
	}

	public static void addFirst(DataComponentType<? extends TooltipProvider> componentType) {
		FIRST.add(componentType);
		hasModdedEntries = true;
	}

	public static void addLast(DataComponentType<? extends TooltipProvider> componentType) {
		LAST.add(componentType);
		hasModdedEntries = true;
	}

	public static synchronized void addBefore(DataComponentType<?> anchor, DataComponentType<? extends TooltipProvider> componentType) {
		requireGraphStillOpen("addBefore");
		BEFORE.computeIfAbsent(anchor, key -> new ArrayList<>()).add(componentType);
		hasModdedEntries = true;
	}

	public static synchronized void addAfter(DataComponentType<?> anchor, DataComponentType<? extends TooltipProvider> componentType) {
		requireGraphStillOpen("addAfter");
		AFTER.computeIfAbsent(anchor, key -> new ArrayList<>()).add(componentType);
		hasModdedEntries = true;
	}

	public static boolean hasModdedEntries() {
		return hasModdedEntries;
	}

	/** Number of registry entries this module handed to the host. For the acceptance report. */
	public static int handedToHostCount() {
		return FIRST.size() + LAST.size();
	}

	/**
	 * The refusal. It is raised at the call that cannot be honoured, not at the event, so the stack
	 * trace names the mod's own registration line.
	 */
	private static void requireGraphStillOpen(String what) {
		if (handedToHost) {
			throw new ItemDivergences.Refusal("FORBRIC-TOOLTIP-ANCHOR-TOO-LATE: "
					+ "ItemComponentTooltipProviderRegistry." + what + "(...) was called after NeoForge's own "
					+ "RegisterTooltipAppendersEvent had already been posted and read. addFirst/addLast are answered "
					+ "at tooltip time and are unaffected, but addBefore/addAfter need a position in the host's "
					+ "component-tooltip graph, and that graph is frozen once ItemTooltipHandler.init() returns. "
					+ "Register at mod initialisation (a Fabric main entrypoint), not later. The anchor also has to "
					+ "be a component type the host's graph knows about: a vanilla tooltip component, or one another "
					+ "mod registered with the host's own event.");
		}
	}

	/** Called by the mixin on the host's own event object, once, before the host reads it. */
	public static synchronized void drainToHost(RegisterTooltipAppendersEvent event) {
		// addFirst/addLast are answered at tooltip time by these two appenders, so they are correct
		// however late the mod registered. POST_CUSTOM is where vanilla's own component list begins
		// (immediately after Item.appendHoverText), and PRE_ITEM_INFO is where it ends (immediately
		// before addDetailsToTooltipTail's debug lines) - which is precisely upstream's index 0 and
		// "after the last vanilla provider".
		if (!FIRST.isEmpty()) {
			event.registerAppender(TooltipLocation.POST_CUSTOM, FIRST_APPENDER);
		}

		if (!LAST.isEmpty()) {
			event.registerAppender(TooltipLocation.PRE_ITEM_INFO, LAST_APPENDER);
		}

		// One appender per component type: the host's registerComponentAppender throws on a duplicate
		// type, so a type anchored to more than one thing cannot be expressed as two calls. Reported
		// by name rather than silently reduced to its first anchor.
		Set<DataComponentType<?>> presented = new HashSet<>();
		Map<DataComponentType<?>, DataComponentType<?>> singleAnchor = new LinkedHashMap<>();
		Set<String> multiAnchor = new HashSet<>();

		for (Map.Entry<DataComponentType<?>, List<DataComponentType<? extends TooltipProvider>>> entry : BEFORE.entrySet()) {
			for (DataComponentType<? extends TooltipProvider> type : entry.getValue()) {
				if (presented.add(type)) {
					singleAnchor.put(type, entry.getKey());
					event.registerComponentAppenderBefore(type, entry.getKey(), appenderFor(type));
				} else if (singleAnchor.get(type) != entry.getKey()) {
					multiAnchor.add(String.valueOf(type));
				}
			}
		}

		for (Map.Entry<DataComponentType<?>, List<DataComponentType<? extends TooltipProvider>>> entry : AFTER.entrySet()) {
			for (DataComponentType<? extends TooltipProvider> type : entry.getValue()) {
				if (presented.add(type)) {
					singleAnchor.put(type, entry.getKey());
					event.registerComponentAppenderAfter(type, entry.getKey(), appenderFor(type));
				} else if (singleAnchor.get(type) != entry.getKey()) {
					multiAnchor.add(String.valueOf(type));
				}
			}
		}

		if (!multiAnchor.isEmpty()) {
			throw new ItemDivergences.Refusal("FORBRIC-TOOLTIP-ANCHOR-MULTI: these component types were registered "
					+ "with more than one addBefore/addAfter anchor: " + multiAnchor + ". NeoForge's "
					+ "RegisterTooltipAppendersEvent registers exactly one appender per component type "
					+ "(registerComponentAppender throws on a duplicate), so only one anchor per type can be "
					+ "expressed. Refused rather than silently keeping the first anchor.");
		}

		handedToHost = true;
	}

	private static TooltipAppender appenderFor(DataComponentType<?> type) {
		return TooltipAppender.createComponentAppender(uncheckedCast(type));
	}

	@SuppressWarnings("unchecked")
	private static <T extends TooltipProvider> DataComponentType<T> uncheckedCast(DataComponentType<?> type) {
		return (DataComponentType<T>) type;
	}

	private static void appendFirst(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
			Player player, TooltipFlag flag, Consumer<Component> consumer) {
		for (DataComponentType<? extends TooltipProvider> type : FIRST) {
			stack.addToTooltip(type, context, display, consumer, flag);
		}
	}

	private static void appendLast(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
			Player player, TooltipFlag flag, Consumer<Component> consumer) {
		for (DataComponentType<? extends TooltipProvider> type : LAST) {
			stack.addToTooltip(type, context, display, consumer, flag);
		}
	}
}
