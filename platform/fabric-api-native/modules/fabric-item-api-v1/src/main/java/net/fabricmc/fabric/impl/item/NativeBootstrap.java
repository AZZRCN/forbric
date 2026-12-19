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
import java.lang.reflect.Modifier;
import java.util.List;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemInstance;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.item.v1.FabricComponentMapBuilder;
import net.fabricmc.fabric.api.item.v1.FabricItem;
import net.fabricmc.fabric.api.item.v1.FabricItemStack;
import net.fabricmc.fabric.mixin.item.EnchantmentBuilderAccessor;

/**
 * This module's Fabric {@code main} entrypoint. It registers nothing: every hook this module publishes
 * is already in place by the time it runs, because they are mixins, interface injections and class
 * tweaks. What it does is <b>measure that they are in place</b>, and say so out loud.
 *
 * <h2>The rule whose violation would be silent</h2>
 *
 * This module publishes six host types as Fabric interfaces and three host methods as Fabric hooks.
 * Every one of them can fail in the same silent way: the type is not actually implemented (a mod's
 * cast throws {@code ClassCastException} somewhere unrelated, or the interface is simply never
 * consulted), or the hook is not actually declared on the class (calls reach the host's own default
 * instead of Fabric's, and the host's default is <em>not</em> Fabric's default). Nothing in a
 * coverage comparison, a member comparison or a clean start can see either.
 *
 * <p>So the guard asks the loaded classes directly:
 *
 * <ol>
 *   <li>every interface the module's class tweaker injects is really implemented by its target;</li>
 *   <li>every method that had to be made <b>concrete</b> is declared by the class that needs it, not
 *       inherited - this covers the three methods that would otherwise be unreachable
 *       ({@code ItemStack.getCraftingRemainder}, {@code ItemStack.supportsEnchantment},
 *       {@code ItemStack.isPrimaryItemFor}) and the two conflicting-default-method pairs
 *       ({@code getCraftingRemainder} again, {@code TooltipFlag.shouldDisplayAllInformation},
 *       {@code DataComponentMap.Builder.getOrDefault}).</li>
 * </ol>
 *
 * <p>A failure throws by name from here, which Forbric reports as
 * {@code FORBRIC_FABRIC_FAILURE ... phase=entrypoint} and the acceptance harness fails on.
 */
public final class NativeBootstrap implements ModInitializer {

	private static volatile boolean installed;

	public NativeBootstrap() {
		// Fabric instantiates entrypoint classes reflectively through their no-arg constructor.
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Idempotent. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		System.out.println("[Forbric] fabric-item-api-v1 native: installing; classLoader="
				+ describeClassLoader());

		verifyBridgesArmed();

		System.out.println("[Forbric] fabric-item-api-v1 native: bridge guard PASSED - every interface this"
				+ " module injects is implemented by its target, and every hook it had to make concrete is"
				+ " declared by the class that needs it, measured on the loaded classes before this line was"
				+ " printed");

		ItemDivergences.reportDeclared();

		installed = true;
		System.out.println("[Forbric] fabric-item-api-v1 native: installed");
	}

	/**
	 * The guard. Every assertion is a fact about the deployed host plus this module's transformed
	 * classes, and every one of them fails in a way that a green start would not show.
	 */
	static void verifyBridgesArmed() {
		// 1. The class tweaker's interface injections.
		requireImplemented(Item.class, FabricItem.class, "transitive-inject-interface Item -> FabricItem");
		requireImplemented(Item.Properties.class, FabricItem.Properties.class, "transitive-inject-interface Item$Properties -> FabricItem$Properties");
		requireImplemented(ItemStack.class, FabricItemStack.class, "transitive-inject-interface ItemStack -> FabricItemStack");
		requireImplemented(DataComponentMap.Builder.class, FabricComponentMapBuilder.class, "transitive-inject-interface DataComponentMap$Builder -> FabricComponentMapBuilder");
		// TooltipFlag -> FabricTooltipFlag is deliberately NOT injected, so it is NOT asserted here.
		// It is the module's one refused interface; the reason, and the two measurements behind it, are
		// in ItemDivergences.NOT_REPRODUCED and in the evidence document. The positive half IS asserted
		// below, because FabricTooltipFlag's only member has to remain reachable.
		requireClass("net.neoforged.neoforge.common.extensions.TooltipFlagExtension",
				"the host interface that already publishes FabricTooltipFlag's only member,"
						+ " shouldDisplayAllInformation(), with the identical signature and the identical default");

		// 2. The methods that are only reachable because they are CONCRETE on the class.
		//
		//    ItemStack.getCraftingRemainder: without it the class inherits two unrelated defaults for
		//    one descriptor (FabricItemStack's and ItemInstanceExtension's) and the first call throws
		//    IncompatibleClassChangeError. With it, the host's answer is unchanged.
		requireDeclaredOn(ItemStack.class, "getCraftingRemainder", new Class<?>[0],
				"ItemStack's concrete getCraftingRemainder(), which resolves the conflicting default methods"
						+ " between FabricItemStack and NeoForge's ItemInstanceExtension");

		//    Item.getCraftingRemainder(ItemInstance): this IS Fabric's stack-aware remainder hook, and
		//    the deployed AbstractFurnaceBlockEntity.consumeFuel, BrewingStandBlockEntity.doBrew and
		//    CraftingRecipe.defaultCraftingReminder all reach it. If it fell back to the host's default,
		//    three of this module's twelve lost injectors would be silently wrong rather than covered.
		requireDeclaredOn(Item.class, "getCraftingRemainder", new Class<?>[] { ItemInstance.class },
				"Item's concrete getCraftingRemainder(ItemInstance), the host hook Fabric's stack-aware"
						+ " crafting remainder is published on");

		//    The two enchantment hooks. NeoForge's patch moved all four call sites onto these, so they
		//    are where Fabric's ALLOW_ENCHANTING event and FabricItem.canBeEnchantedWith are consulted.
		requireDeclaredOn(ItemStack.class, "supportsEnchantment", new Class<?>[] { Holder.class },
				"ItemStack's concrete supportsEnchantment(Holder), the host hook the anvil, /enchant and"
						+ " enchant_randomly all call");
		requireDeclaredOn(ItemStack.class, "isPrimaryItemFor", new Class<?>[] { Holder.class },
				"ItemStack's concrete isPrimaryItemFor(Holder), the host hook the enchanting table's"
						+ " candidate filter is a method reference to");

		//    The two other conflicting-default-method resolutions.
		requireDeclaredOn(DataComponentMap.Builder.class, "getOrDefault", new Class<?>[] { DataComponentType.class, Object.class },
				"DataComponentMap$Builder's concrete getOrDefault(DataComponentType, Object), which resolves the"
						+ " conflicting default methods between FabricComponentMapBuilder and DataComponentGetter");

		// 3. The one class the tooltip bridge depends on, so that a host that renamed it fails here
		//    rather than at the first tooltip.
		requireClass("net.neoforged.neoforge.common.tooltip.ItemTooltipHandler",
				"the host's component-tooltip ordering registry, which this module's addFirst/addLast/addBefore/"
						+ "addAfter are re-expressed on");
		requireClass("net.neoforged.neoforge.event.RegisterTooltipAppendersEvent",
				"the host event ItemTooltipHandlerMixin drains Fabric's tooltip registry into");

		// 4. The enchantment bridge. EnchantmentUtil is the only firer of the two EnchantmentEvents,
		//    and it reaches Enchantment.Builder's private fields through the accessor mixin. If the
		//    accessor did not merge, EnchantmentUtil would fail at the first data-driven enchantment
		//    (ClassCastException) - or, worse, the builder would be modified without the event
		//    listeners ever being reached. The mixin class itself must also be present in the jar.
		requireClass("net.fabricmc.fabric.impl.item.EnchantmentUtil",
				"the class that fires EnchantmentEvents.MODIFY and MODIFY_WITH_LOOKUP");
		requireImplemented(Enchantment.Builder.class, EnchantmentBuilderAccessor.class,
				"mixin accessor EnchantmentBuilderAccessor -> Enchantment$Builder");
	}

	private static void requireImplemented(Class<?> target, Class<?> iface, String what) {
		if (!iface.isAssignableFrom(target)) {
			throw new IllegalStateException("FORBRIC-ITEM-BRIDGE-NOT-ARMED: " + target.getName()
					+ " does not implement " + iface.getName() + ", so " + what + " did not take effect."
					+ " A mod casting to it would fail with ClassCastException, and every hook it declares is"
					+ " unreachable. [target loader=" + loaderOf(target) + " interfaces="
					+ java.util.Arrays.toString(target.getInterfaces()) + "; interface loader=" + loaderOf(iface) + "]");
		}
	}

	private static String loaderOf(Class<?> type) {
		ClassLoader loader = type.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getClass().getSimpleName() + "@"
				+ Integer.toHexString(System.identityHashCode(loader));
	}

	private static void requireDeclaredOn(Class<?> owner, String name, Class<?>[] parameters, String what) {
		Method method;

		try {
			method = owner.getMethod(name, parameters);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException("FORBRIC-ITEM-BRIDGE-NOT-ARMED: " + owner.getName() + "." + name
					+ " does not resolve at all, so " + what + " is missing and its callers reach whatever the"
					+ " host's default was - or nothing.", e);
		}

		if (method.getDeclaringClass() != owner) {
			throw new IllegalStateException("FORBRIC-ITEM-BRIDGE-NOT-ARMED: " + owner.getName() + "." + name
					+ " resolves to " + method.getDeclaringClass().getName() + " instead of being declared by "
					+ owner.getName() + ", so " + what + " did not take effect. The call would silently reach a"
					+ " default method that is not Fabric's.");
		}

		if (Modifier.isAbstract(method.getModifiers())) {
			throw new IllegalStateException("FORBRIC-ITEM-BRIDGE-NOT-ARMED: " + owner.getName() + "." + name
					+ " is abstract on " + owner.getName() + "; " + what + " did not take effect.");
		}
	}

	private static void requireClass(String name, String what) {
		try {
			Class.forName(name, false, NativeBootstrap.class.getClassLoader());
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException("FORBRIC-ITEM-BRIDGE-NOT-ARMED: " + name + " is not on this host's"
					+ " class path, so " + what + " cannot exist. This module was written against the deployed"
					+ " NeoForge 26.2.0.88.", e);
		}
	}

	/** Divergence and refusal names this module declares. For the acceptance mod and the harness. */
	public static List<String> notReproduced() {
		return ItemDivergences.notReproduced();
	}

	/** Divergence names reported so far in this run. For the acceptance mod. */
	public static List<String> reportedDivergences() {
		return ItemDivergences.reported();
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}

	static {
		Runtime.getRuntime().addShutdownHook(new Thread(ItemDivergences::printOnShutdown,
				"forbric-native-item-api-ledger"));
	}
}
