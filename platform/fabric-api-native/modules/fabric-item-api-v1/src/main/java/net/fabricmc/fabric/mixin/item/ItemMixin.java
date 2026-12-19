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

package net.fabricmc.fabric.mixin.item;

import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemInstance;
import net.minecraft.world.item.ItemStackTemplate;

import net.fabricmc.fabric.api.item.v1.CustomDamageHandler;
import net.fabricmc.fabric.api.item.v1.EquipmentSlotProvider;
import net.fabricmc.fabric.api.item.v1.FabricItem;
import net.fabricmc.fabric.impl.item.FabricItemInternals;
import net.fabricmc.fabric.impl.item.ItemBridge;
import net.fabricmc.fabric.impl.item.ItemExtensions;

/**
 * Upstream's {@code Item$} mixin, plus the one method that makes Fabric's stack-aware crafting
 * remainder reach the call sites NeoForge moved.
 *
 * <p>Upstream's {@code @Inject} at {@code Item.<init>(Properties)}'s RETURN and the four
 * {@link ItemExtensions} accessors are reproduced verbatim: {@code Item.<init>} still exists with
 * that exact descriptor in the deployed jar.
 *
 * <p>The added method is the module's answer to the module's own worst measurement. Three of this
 * module's twelve lost injectors are upstream redirects of
 * {@code INVOKE Lnet/minecraft/world/item/Item;getCraftingRemainder()...} inside
 * {@code AbstractFurnaceBlockEntity.consumeFuel}, {@code BrewingStandBlockEntity.doBrew} and
 * {@code CraftingRecipe.defaultCraftingReminder}. NeoForge did not delete the concept; it re-homed it,
 * exactly as Fabric itself later did: the deployed call sites read
 * {@code ItemStack.getCraftingRemainder()}, which {@code ItemInstanceExtension} implements as
 * {@code Item.getCraftingRemainder(ItemInstance)}. That interface method <b>is</b> the host's
 * stack-aware remainder hook, and it is the same concept as {@code FabricItem}'s. Overriding it here
 * makes every one of those call sites - and the three upstream redirects - unnecessary, because the
 * host already asks its question at the same moment upstream asked its own (before {@code shrink},
 * in both furnace and brewing stand, as NeoForge's own patch comment says).
 */
@Mixin(Item.class)
abstract class ItemMixin implements ItemExtensions, FabricItem {
	@Unique
	@Nullable
	private EquipmentSlotProvider equipmentSlotProvider;

	@Unique
	@Nullable
	private CustomDamageHandler customDamageHandler;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void onConstruct(Item.Properties properties, CallbackInfo info) {
		FabricItemInternals.onBuild(properties, (Item) (Object) this);
	}

	/**
	 * Fabric's stack-aware crafting remainder, published as the host's own item-side hook.
	 *
	 * <p>Not annotated {@code @Override}: the mixin class does not implement
	 * {@code net.neoforged.neoforge.common.extensions.IItemExtension} (adding that to the mixin would
	 * make Mixin add the host interface to {@link Item} a second time). The descriptor is the
	 * interface's, which is what makes this a concrete override of a default method on the target.
	 */
	public ItemStackTemplate getCraftingRemainder(ItemInstance instance) {
		return ItemBridge.craftingRemainder((Item) (Object) this, instance);
	}

	@Override
	@Nullable
	public EquipmentSlotProvider fabric_getEquipmentSlotProvider() {
		return equipmentSlotProvider;
	}

	@Override
	public void fabric_setEquipmentSlotProvider(@Nullable EquipmentSlotProvider equipmentSlotProvider) {
		this.equipmentSlotProvider = equipmentSlotProvider;
	}

	@Override
	@Nullable
	public CustomDamageHandler fabric_getCustomDamageHandler() {
		return customDamageHandler;
	}

	@Override
	public void fabric_setCustomDamageHandler(@Nullable CustomDamageHandler handler) {
		this.customDamageHandler = handler;
	}
}
