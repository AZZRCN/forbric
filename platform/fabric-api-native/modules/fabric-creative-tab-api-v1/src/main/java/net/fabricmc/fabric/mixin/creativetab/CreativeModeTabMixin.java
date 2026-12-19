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

package net.fabricmc.fabric.mixin.creativetab;

import java.util.Collection;
import java.util.LinkedList;
import java.util.Objects;
import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.ItemStack;

import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.fabricmc.fabric.api.creativetab.v1.FabricCreativeModeTabOutput;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.impl.creativetab.CreativeModeTabEventsImpl;
import net.fabricmc.fabric.impl.creativetab.FabricCreativeModeTabImpl;

@Mixin(CreativeModeTab.class)
abstract class CreativeModeTabMixin implements FabricCreativeModeTabImpl {
	@Shadow
	private Collection<ItemStack> displayItems;

	@Shadow
	private Set<ItemStack> displayItemsSearchTab;

	/**
	 * The tab's page index, or {@code null} when it has never been assigned one.
	 *
	 * <p><b>This field deliberately carries NO initialiser, and that is a REPAIR rather than a
	 * transcription.</b> Upstream writes {@code @Unique private int page = -1;}. On this host a
	 * {@code @Unique} <b>instance</b> field initialiser of a mixin is merged into the target as a
	 * field but its initialiser is <b>never written</b>: the field is added, nothing assigns it, the
	 * log stays clean and every member comparison still passes. That was measured for
	 * {@code fabric-registry-sync-v0}'s {@code MappedRegistryMixin}, where the same shape produced a
	 * {@code NullPointerException} out of the first registry registration
	 * ({@code probe/evidence/UNIQUE-FIELD-INITIALISER-DETECTION-2026-10-06.md}), and
	 * {@code fabric-resource-loader-v1} rewrote two more of this shape for the same reason.
	 *
	 * <p>For an {@code int} the symptom is quieter and would not name anything: the field would simply
	 * stay {@code 0}, so upstream's {@code page < 0} test would never be true and
	 * {@code fabric_getPage()} would answer {@code 0} instead of throwing
	 * {@code IllegalStateException("Creative mode tab has no page")}. No exception is thrown at the
	 * point of the defect, and the wrong answer - "this tab is on page 0" - is indistinguishable from
	 * a legitimate one.
	 *
	 * <p>The field is therefore {@code Integer} and {@code null} is the unset state. That is the same
	 * predicate for every state upstream can reach: the only negative value upstream ever stores is
	 * the {@code -1} in its own field declaration, {@code fabric_setPage(int)} and
	 * {@code fabric_getPage()} are its only writer and reader, and it is a private field of a mixin
	 * that no other class can name.
	 */
	@Unique
	private Integer page;

	@SuppressWarnings("ConstantConditions")
	@Inject(method = "buildContents", at = @At("TAIL"))
	public void getStacks(CreativeModeTab.ItemDisplayParameters context, CallbackInfo ci) {
		final CreativeModeTab self = (CreativeModeTab) (Object) this;
		final ResourceKey<CreativeModeTab> resourceKey = BuiltInRegistries.CREATIVE_MODE_TAB.getResourceKey(self).orElseThrow(() -> new IllegalStateException("Unregistered creative mode tab : " + self));

		// Do not modify special creative mode tabs (except Game Master Blocks) at all.
		// Special creative mode tabs include Saved Hotbars, Search, and Survival Inventory.
		// Note, search gets modified as part of the parent creative mode tab.
		if (self.isAlignedRight() && resourceKey != CreativeModeTabs.OP_BLOCKS) return;

		// Sanity check for the injection point. It should be after these fields are set.
		Objects.requireNonNull(displayItems, "displayStacks");
		Objects.requireNonNull(displayItemsSearchTab, "searchTabStacks");

		// Convert the entries to lists
		var mutableDisplayStacks = new LinkedList<>(displayItems);
		var mutableSearchTabStacks = new LinkedList<>(displayItemsSearchTab);
		var entries = new FabricCreativeModeTabOutput(context, mutableDisplayStacks, mutableSearchTabStacks);

		// Now trigger the events
		if (resourceKey != CreativeModeTabs.OP_BLOCKS || context.hasPermissions()) {
			final Event<CreativeModeTabEvents.ModifyOutput> modifyEntriesEvent = CreativeModeTabEventsImpl.getModifyOutputEvent(resourceKey);

			if (modifyEntriesEvent != null) {
				modifyEntriesEvent.invoker().modifyOutput(entries);
			}

			CreativeModeTabEvents.MODIFY_OUTPUT_ALL.invoker().modifyOutput(self, entries);
		}

		// Convert the stacks back to sets after the events had a chance to modify them
		displayItems.clear();
		displayItems.addAll(mutableDisplayStacks);

		displayItemsSearchTab.clear();
		displayItemsSearchTab.addAll(mutableSearchTabStacks);
	}

	@Override
	public int fabric_getPage() {
		if (page == null) {
			throw new IllegalStateException("Creative mode tab has no page");
		}

		return page;
	}

	@Override
	public void fabric_setPage(int page) {
		this.page = page;
	}
}
