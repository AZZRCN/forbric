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

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.tooltip.ItemTooltipHandler;
import net.neoforged.neoforge.event.RegisterTooltipAppendersEvent;

import net.fabricmc.fabric.impl.item.ItemComponentTooltipProviderRegistryImpl;

/**
 * The single join point between Fabric's component-tooltip ordering registry and the host's.
 *
 * <p>{@code ItemTooltipHandler.init()} builds the host's component-tooltip graph, posts
 * {@link RegisterTooltipAppendersEvent} so mods can add edges to it, and then freezes it into
 * {@code MIDDLE_APPENDERS}. The event object is the only handle on that graph, and it exists for one
 * statement. This mixin takes it before the host reads it.
 *
 * <p>Nothing else is reimplemented: after the drain, the ordering is the host's own topological sort
 * over the host's own graph, using the host's own vanilla order. That is why five upstream injectors
 * into {@code ItemStack.addDetailsToTooltip} are unnecessary here - and why they are not merely
 * retargeted, since the method upstream targeted has become a dead one.
 *
 * <p>The target is written as a <b>string</b> on purpose: {@code net.neoforged.fml.ModLoader} is FML,
 * which this project's module compile class path deliberately does not contain, and naming it in a
 * selector costs nothing at compile time. {@code require} is left at the config's
 * {@code defaultRequire: 1}, so if this call ever moves, the launch fails by name rather than this
 * module quietly ceasing to register anything.
 */
@Mixin(ItemTooltipHandler.class)
public class ItemTooltipHandlerMixin {
	@WrapOperation(method = "init", at = @At(value = "INVOKE", target = "Lnet/neoforged/fml/ModLoader;postEvent(Lnet/neoforged/bus/api/Event;)V"))
	private static void forbric$drainFabricTooltipRegistry(Event event, Operation<Void> original) {
		if (event instanceof RegisterTooltipAppendersEvent appenders) {
			ItemComponentTooltipProviderRegistryImpl.drainToHost(appenders);
		}

		original.call(event);
	}
}
