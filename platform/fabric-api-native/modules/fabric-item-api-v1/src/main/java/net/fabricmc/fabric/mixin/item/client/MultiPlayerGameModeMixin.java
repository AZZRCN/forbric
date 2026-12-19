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

package net.fabricmc.fabric.mixin.item.client;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.world.item.ItemStack;

import net.fabricmc.fabric.api.item.v1.FabricItem;

/**
 * {@code FabricItem.allowContinuingBlockBreaking} - upstream's own logic, on the host's new
 * instruction.
 *
 * <p>This is the twelfth lost injector and it is <b>reproduced</b>, not refused. What NeoForge did
 * here is the same thing it did to the crafting remainder and the enchantment checks: it replaced a
 * vanilla call with its own hook on the identical concept. Deployed
 * {@code MultiPlayerGameMode.sameDestroyTarget} is
 * <pre>
 *   return pos.equals(destroyBlockPos) &amp;&amp; !destroyingItem.shouldCauseBlockBreakReset(selected);
 * </pre>
 * where vanilla was {@code ... &amp;&amp; ItemStack.isSameItemSameComponents(destroyingItem, selected)}, and
 * {@code IItemExtension.shouldCauseBlockBreakReset(old, new)} defaults to
 * {@code !ItemStack.isSameItemSameComponents(old, new)} - the same expression, exactly
 * ({@code javap -c} on the deployed jar, offsets 22-38).
 *
 * <p>So the redirect moves to the replacement call and computes upstream's answer, with the host's
 * answer as the base and Fabric's hook as a <b>superset</b> on top of it:
 * <ul>
 *   <li>the host says the stack did not change &rarr; unchanged, exactly as before;</li>
 *   <li>the host says it changed, but the item wants to continue (same item, and
 *       {@code allowContinuingBlockBreaking} returns true) &rarr; unchanged, which is Fabric's rule;</li>
 *   <li>otherwise &rarr; changed, exactly as the host said.</li>
 * </ul>
 * The middle clause is the only way this can differ from the host, and it differs only because a
 * Fabric mod asked it to; a NeoForge item that overrides
 * {@code IItemExtension.shouldCauseBlockBreakReset} still gets its own answer whenever the Fabric
 * hook is not engaged.
 */
@Mixin(MultiPlayerGameMode.class)
public class MultiPlayerGameModeMixin {
	@Shadow
	@Final
	private Minecraft minecraft;

	@Redirect(
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/world/item/ItemStack;shouldCauseBlockBreakReset(Lnet/minecraft/world/item/ItemStack;)Z"
			),
			method = "sameDestroyTarget"
	)
	private boolean fabricItemContinueBlockBreakingInject(ItemStack destroyingItem, ItemStack selected) {
		// The host's own answer, asked exactly as the host would have asked it.
		if (!destroyingItem.shouldCauseBlockBreakReset(selected)) {
			return false;
		}

		// The stack changed and the host is about to reset block breaking progress. Fabric's rule:
		// the item may ask to continue, and only on the client, where the player is available.
		if (destroyingItem.is(selected.getItem())
				&& ((FabricItem) destroyingItem.getItem()).allowContinuingBlockBreaking(this.minecraft.player, destroyingItem, selected)) {
			return false;
		}

		return true;
	}
}
