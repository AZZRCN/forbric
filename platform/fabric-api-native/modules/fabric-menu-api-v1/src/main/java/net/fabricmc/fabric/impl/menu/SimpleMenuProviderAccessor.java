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

import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.MenuConstructor;

/**
 * The seam javac needs to read {@code SimpleMenuProvider}'s menu constructor.
 *
 * <h2>Why this exists</h2>
 *
 * <p>Upstream's {@code ServerPlayerMixin} tests
 * {@code factory instanceof SimpleMenuProvider simpleFactory && simpleFactory.menuConstructor instanceof ExtendedMenuProvider}
 * because {@code SimpleMenuProvider} is how a mod wraps a factory without implementing
 * {@code MenuProvider} itself. That field is <b>private</b> in the deployed
 * {@code net.minecraft.world.SimpleMenuProvider}. This module's class tweaker carries upstream's own
 * {@code accessible field net/minecraft/world/SimpleMenuProvider menuConstructor ...} line for it, so
 * the field <b>is</b> public at runtime — but the class-tweaker translation happens when the game
 * loads, and <b>javac compiles against the unmodified jar</b>, where the field is still private.
 * Loom closes that gap for upstream by rewriting the jar it compiles against; this module closes it
 * with a shadow, which is the same device {@code fabric-item-api-v1} used for
 * {@code Item.Properties.componentInitializer}.
 *
 * <p>The bytecode is identical either way — one {@code getfield} on the same field — so this is a
 * compile seam and not a behaviour change.
 *
 * <p>The accessor is an <b>interface implemented by the mixin</b> rather than a class with a static
 * helper, because a caller then needs no reference to any mixin type at all: it asks the object it
 * already has, with an {@code instanceof} first. That keeps the mixin class out of the module's call
 * graph entirely.
 */
public interface SimpleMenuProviderAccessor {
	/** {@return the menu constructor a {@link SimpleMenuProvider} wraps}, read through the shadow. */
	MenuConstructor forbric_getMenuConstructor();

	/**
	 * {@return the wrapped menu constructor, or {@code null} when this provider is not a
	 * {@code SimpleMenuProvider}}.
	 *
	 * <p>The {@code instanceof} is what makes the cast safe; the accessor interface is applied to
	 * {@code SimpleMenuProvider} and to nothing else.
	 */
	static MenuConstructor menuConstructorOf(MenuProvider provider) {
		if (provider instanceof SimpleMenuProvider) {
			return ((SimpleMenuProviderAccessor) provider).forbric_getMenuConstructor();
		}

		return null;
	}
}
