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

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.Holder;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemInstance;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;

import net.fabricmc.fabric.api.item.v1.EnchantingContext;
import net.fabricmc.fabric.api.item.v1.EnchantmentEvents;
import net.fabricmc.fabric.api.item.v1.FabricItem;
import net.fabricmc.fabric.api.util.TriState;

/**
 * The bridges between this module's hooks and the hooks the deployed host already has.
 *
 * <p>Three of Fabric's hooks have an exact counterpart in NeoForge 26.2 that sits on the
 * <b>same</b> concept and is consulted at the <b>same</b> call sites:
 *
 * <table>
 *   <caption>Fabric hook and its deployed host counterpart</caption>
 *   <tr><th>Fabric</th><th>NeoForge 26.2 (deployed)</th></tr>
 *   <tr><td>{@code FabricItem.getCraftingRemainder(ItemStack)}</td>
 *       <td>{@code IItemExtension.getCraftingRemainder(ItemInstance)}, reached from
 *           {@code ItemStack.getCraftingRemainder()} via {@code ItemInstanceExtension}</td></tr>
 *   <tr><td>{@code FabricItem.canBeEnchantedWith(stack, holder, ACCEPTABLE)}</td>
 *       <td>{@code IItemStackExtension.supportsEnchantment(Holder)} &rarr;
 *           {@code IItemExtension.supportsEnchantment(ItemStack, Holder)}</td></tr>
 *   <tr><td>{@code FabricItem.canBeEnchantedWith(stack, holder, PRIMARY)}</td>
 *       <td>{@code IItemStackExtension.isPrimaryItemFor(Holder)} &rarr;
 *           {@code IItemExtension.isPrimaryItemFor(ItemStack, Holder)}</td></tr>
 * </table>
 *
 * <p>This class therefore does <b>not</b> replace the host's hooks. It makes each host hook consult
 * Fabric's hook <b>when a Fabric mod has actually engaged one</b>, and otherwise returns the host's
 * own answer unchanged. That is what keeps this module from being a lie in either direction: a
 * Fabric mod's override is honoured, and a host call site whose <em>default</em> answer is not
 * Fabric's default answer is not silently rewritten.
 *
 * <p>The one case where the two differ by default is worth naming here because it is the reason the
 * fall-through exists at all. NeoForge's patch folded two clauses that vanilla kept <em>outside</em>
 * these calls into the calls themselves &mdash; {@code stack.is(Items.ENCHANTED_BOOK)} for
 * {@code supportsEnchantment}, and {@code stack.getItem() == Items.BOOK} for
 * {@code isPrimaryItemFor}. Fabric's default answer for those two has no such clause. Where a Fabric
 * hook <em>does</em> engage, the host's folded clause is restored explicitly (it is the host's own
 * expression, reproduced verbatim), so the answer is Fabric's hook combined with the clause vanilla
 * would have applied around it.
 */
public final class ItemBridge {

	/**
	 * Whether an item's class <b>declares</b> {@code FabricItem.canBeEnchantedWith} itself, as opposed
	 * to inheriting the interface default that is injected into {@link Item}.
	 *
	 * <p>This is the only reliable way to tell "a mod meant to answer" from "nobody has an opinion":
	 * {@code FabricItem.canBeEnchantedWith}'s default is vanilla's {@code Enchantment.canEnchant},
	 * which is <em>not</em> the host's default, so calling it unconditionally would silently change
	 * vanilla behaviour at every call site the host routed through its own hook.
	 *
	 * <p>Cached per class: this runs on the anvil/enchanting-table/loot path, and a reflective lookup
	 * per call would be a real cost. The cache is keyed by class, and every mod's item classes are
	 * stable for the life of the process.
	 */
	private static final Map<Class<?>, Boolean> ENCHANT_HOOK_OVERRIDDEN = new ConcurrentHashMap<>();

	private ItemBridge() {
	}

	/** Whether {@code item} overrides {@link FabricItem#canBeEnchantedWith}. */
	public static boolean overridesCanBeEnchantedWith(Item item) {
		return ENCHANT_HOOK_OVERRIDDEN.computeIfAbsent(item.getClass(), ItemBridge::computeOverride);
	}

	private static boolean computeOverride(Class<?> itemClass) {
		try {
			Method method = itemClass.getMethod("canBeEnchantedWith", ItemStack.class, Holder.class, EnchantingContext.class);
			return method.getDeclaringClass() != FabricItem.class;
		} catch (NoSuchMethodException | SecurityException e) {
			// Cannot happen for an Item: FabricItem is interface-injected into Item, so the method is
			// always present. If it ever stops being present that is a fact about this module, and
			// answering "no opinion" sends the call to the host's own hook rather than to a guess.
			return false;
		}
	}

	/**
	 * The body of {@code IItemExtension.getCraftingRemainder(ItemInstance)} as this module publishes
	 * it: Fabric's stack-aware hook when the instance is a stack, and the host's own no-arg answer
	 * otherwise.
	 */
	public static ItemStackTemplate craftingRemainder(Item item, ItemInstance instance) {
		if (instance instanceof ItemStack stack) {
			return ((FabricItem) item).getCraftingRemainder(stack);
		}

		// The host's ItemInstanceExtension default answers with Item.getCraftingRemainder() for a
		// non-stack instance (an ItemStackTemplate). Reproduced verbatim rather than guessed.
		return item.getCraftingRemainder();
	}

	/**
	 * The body of {@code IItemStackExtension.supportsEnchantment(Holder)} as this module publishes it.
	 */
	public static boolean supportsEnchantment(ItemStack stack, Holder<Enchantment> enchantment) {
		// The book clause is the host's own, folded into supportsEnchantment by NeoForge's patch:
		// vanilla AnvilMenu OR-ed input.is(Items.ENCHANTED_BOOK) around the canEnchant call, and the
		// patch moved that clause inside. Restoring it in the branches where Fabric answers keeps the
		// anvil's vanilla semantics; the divergence at the two call sites that had no such clause is
		// declared by name in ItemDivergences.
		boolean enchantedBook = stack.is(Items.ENCHANTED_BOOK);

		TriState state = EnchantmentEvents.ALLOW_ENCHANTING.invoker()
				.allowEnchanting(enchantment, stack, EnchantingContext.ACCEPTABLE);

		if (state != TriState.DEFAULT) {
			return state.get() || enchantedBook;
		}

		Item item = stack.getItem();

		if (overridesCanBeEnchantedWith(item)) {
			return ((FabricItem) item).canBeEnchantedWith(stack, enchantment, EnchantingContext.ACCEPTABLE) || enchantedBook;
		}

		// No Fabric hook is engaged. The host's answer is the host's answer - including the host's own
		// IItemExtension override, if a NeoForge mod provided one. Reproducing Fabric's default here
		// instead would drop the book clause at every one of the host's four call sites.
		return ((net.neoforged.neoforge.common.extensions.IItemExtension) item)
				.supportsEnchantment(stack, enchantment);
	}

	/**
	 * The body of {@code IItemStackExtension.isPrimaryItemFor(Holder)} as this module publishes it.
	 */
	public static boolean isPrimaryItemFor(ItemStack stack, Holder<Enchantment> enchantment) {
		// The host's own clause, moved in from EnchantmentHelper.getAvailableEnchantmentResults by the
		// patch; see supportsEnchantment above for why it is restored rather than dropped.
		boolean book = stack.is(Items.BOOK);

		TriState state = EnchantmentEvents.ALLOW_ENCHANTING.invoker()
				.allowEnchanting(enchantment, stack, EnchantingContext.PRIMARY);

		if (state != TriState.DEFAULT) {
			return book || state.get();
		}

		Item item = stack.getItem();

		if (overridesCanBeEnchantedWith(item)) {
			return book || ((FabricItem) item).canBeEnchantedWith(stack, enchantment, EnchantingContext.PRIMARY);
		}

		return ((net.neoforged.neoforge.common.extensions.IItemExtension) item)
				.isPrimaryItemFor(stack, enchantment);
	}

	/** Whether a Fabric hook would answer for this stack. Used by the install-time guard. */
	public static boolean fabricEnchantHookEngaged(ItemStack stack) {
		return overridesCanBeEnchantedWith(stack.getItem());
	}
}
