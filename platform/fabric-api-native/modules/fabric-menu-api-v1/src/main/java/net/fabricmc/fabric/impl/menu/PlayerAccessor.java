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

package net.fabricmc.fabric.impl.menu;

import net.minecraft.world.inventory.AbstractContainerMenu;

/**
 * The accessor {@code PlayerMixin} implements, so this module's mixins can read the player's open
 * menu without naming a {@code @Shadow} that Mixin cannot locate.
 *
 * <p>An interface on the {@code impl} side rather than a bare accessor method on the mixin, so the
 * caller — {@code ServerPlayerMixin}, whose target is {@code ServerPlayer} — casts to a type that
 * exists on the object at runtime instead of referencing another mixin class. See
 * {@code PlayerMixin} for why the accessor is applied to {@code Player} and not to the final
 * {@code ServerPlayer}.
 */
public interface PlayerAccessor {
	/** {@return the menu this player currently has open}. */
	AbstractContainerMenu forbric_getContainerMenu();
}
