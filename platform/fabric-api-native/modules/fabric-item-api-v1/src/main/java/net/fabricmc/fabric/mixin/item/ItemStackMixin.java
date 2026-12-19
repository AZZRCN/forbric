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

import java.util.function.Consumer;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import org.apache.commons.lang3.mutable.MutableBoolean;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemInstance;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.enchantment.Enchantment;

import net.fabricmc.fabric.api.item.v1.CustomDamageHandler;
import net.fabricmc.fabric.api.item.v1.FabricItemStack;
import net.fabricmc.fabric.impl.item.ItemBridge;
import net.fabricmc.fabric.impl.item.ItemExtensions;

/**
 * {@code ItemStack}, and the three places where this module has to overrule a default method rather
 * than merely add one.
 *
 * <h2>1. {@code getCraftingRemainder()} - a conflict, not a hook</h2>
 *
 * The deployed {@code ItemStack} declares {@code implements IItemStackExtension}, whose parent
 * {@code ItemInstanceExtension} declares
 * {@code default ItemStackTemplate getCraftingRemainder()}. Fabric's {@code FabricItemStack} declares
 * a default with the <b>identical descriptor</b>. Interface-injecting {@code FabricItemStack} into
 * {@code ItemStack} therefore gives the class two unrelated maximally-specific defaults for one
 * signature, and the JVM refuses that at the first {@code invokevirtual} with
 * {@code IncompatibleClassChangeError: Conflicting default methods}. The conflict is real and is
 * asserted mechanically by {@code ContractCheck} - see the module's evidence document.
 *
 * <p>A concrete method on the target resolves it. This one returns exactly what the host's own
 * default returned, because <code>Item.getCraftingRemainder(ItemInstance)</code> is what
 * {@code ItemMixin} now implements, and that is where Fabric's hook is consulted. So the conflict is
 * resolved without changing a single answer, and without upstream's three redirects.
 *
 * <h2>2. {@code supportsEnchantment} / {@code isPrimaryItemFor} - four lost injectors, two methods</h2>
 *
 * Upstream redirects {@code Enchantment.canEnchant} and {@code Enchantment.isPrimaryItem} at four
 * call sites. NeoForge's patch replaced all four calls: the anvil, {@code /enchant} and
 * {@code enchant_randomly} now call {@code ItemStack.supportsEnchantment(Holder)}, and the enchanting
 * table's candidate filter is the method reference {@code itemStack::isPrimaryItemFor}. The
 * {@code canEnchant} / {@code isPrimaryItem} methods are still in the deployed jar - they are simply
 * never called, which is the silent-failure shape of section 7.1.14. Reproducing them here as concrete
 * overrides of the two {@code IItemStackExtension} defaults reaches all four sites, reaches the method
 * reference (which no {@code @At} selector can), and reaches any future call site, at the same moment
 * upstream reached its own.
 *
 * <h2>3. {@code hurtAndBreak} - upstream's {@code @WrapOperation}, unchanged</h2>
 *
 * The target method still exists with its exact upstream descriptor, so this part is a verbatim
 * reproduction of upstream's {@code CustomDamageHandler} hook.
 */
@Mixin(ItemStack.class)
public abstract class ItemStackMixin implements FabricItemStack {
	@Shadow
	public abstract Item getItem();

	@Shadow
	public abstract void shrink(int i);

	@Override
	public @Nullable ItemStackTemplate getCraftingRemainder() {
		return this.getItem().getCraftingRemainder((ItemInstance) (Object) this);
	}

	/**
	 * The deployed host's stack-side enchantment hook, answered by Fabric's hooks.
	 *
	 * <p>Not annotated {@code @Override} for the same reason as in {@code ItemMixin}: the mixin class
	 * does not declare {@code IItemStackExtension}.
	 */
	public boolean supportsEnchantment(Holder<Enchantment> enchantment) {
		return ItemBridge.supportsEnchantment((ItemStack) (Object) this, enchantment);
	}

	/** The deployed host's primary-item hook, answered by Fabric's hooks. See above. */
	public boolean isPrimaryItemFor(Holder<Enchantment> enchantment) {
		return ItemBridge.isPrimaryItemFor((ItemStack) (Object) this, enchantment);
	}

	/**
	 * Upstream's {@code CustomDamageHandler} hook. The only thing that changed is the descriptor of the
	 * call it wraps: upstream wraps {@code hurtAndBreak(int, ServerLevel, ServerPlayer, Consumer)} and
	 * the deployed jar's outer method calls {@code hurtAndBreak(int, ServerLevel, LivingEntity,
	 * Consumer)} ({@code javap -p -c}, offset 33). Same statement, same moment, one parameter type
	 * widened by the host.
	 */
	@WrapOperation(method = "hurtAndBreak(ILnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;hurtAndBreak(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;Ljava/util/function/Consumer;)V"))
	private void hookDamage(ItemStack instance, int amount, ServerLevel serverLevel, LivingEntity target, Consumer<Item> consumer, Operation<Void> original, @Local(argsOnly = true) LivingEntity entity, @Local(argsOnly = true) EquipmentSlot slot) {
		CustomDamageHandler handler = ((ItemExtensions) getItem()).fabric_getCustomDamageHandler();

		/*
			This is called by creative mode players, post-24w21a.
			The other damage method (which original.call discards) handles the creative mode check.
			Since it doesn't make sense to call an event to calculate a to-be-discarded value
			(and to prevent mods from breaking item stacks in Creative mode),
			we preserve the pre-24w21a behavior of not calling in creative mode.
		*/

		if (handler != null && !entity.hasInfiniteMaterials()) {
			// Track whether an item has been broken by custom handler
			MutableBoolean mut = new MutableBoolean(false);
			amount = handler.hurtAndBreak((ItemStack) (Object) this, amount, entity, slot, () -> {
				mut.setTrue();
				this.shrink(1);
				consumer.accept(this.getItem());
			});

			// If item is broken, there's no reason to call the original.
			if (mut.booleanValue()) return;
		}

		original.call(instance, amount, serverLevel, target, consumer);
	}
}
