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

package net.fabricmc.fabric.mixin.menu;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.inventory.MenuConstructor;

import net.fabricmc.fabric.impl.menu.SimpleMenuProviderAccessor;

/**
 * The Mixin half of {@link SimpleMenuProviderAccessor}: it makes the deployed
 * {@code SimpleMenuProvider} answer {@code forbric_getMenuConstructor()} out of its own private
 * field, which is what a caller inside this module needs and javac cannot see.
 *
 * <p>See that interface for why the seam exists and why it changes no bytecode: the field is read
 * with one {@code getfield}, exactly as upstream reads it after Loom has applied the class tweaker.
 */
@Mixin(SimpleMenuProvider.class)
public abstract class SimpleMenuProviderMixin implements SimpleMenuProviderAccessor {
	@Shadow
	private MenuConstructor menuConstructor;

	@Override
	public MenuConstructor forbric_getMenuConstructor() {
		return this.menuConstructor;
	}
}
