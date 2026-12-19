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
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.resources.DependantName;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;

import net.fabricmc.fabric.api.item.v1.FabricItem;
import net.fabricmc.fabric.impl.item.ItemPropertiesAccess;

/**
 * Upstream's {@code ItemPropertiesMixin}, plus the two accessors that stand in for a field javac
 * cannot see.
 *
 * <p>Both shadowed fields still exist with the descriptors named here in the deployed jar:
 * {@code Item$Properties.model} ({@code private final DependantName<Item, Identifier>}) and
 * {@code Item$Properties.id} ({@code private ResourceKey<Item>}). {@code @Shadow} needs no access
 * from the compiler, which is why the class tweaker's one {@code accessible field} directive is not
 * required for this module to build - only for anything that names the field directly, and after
 * this mixin nothing does.
 */
@Mixin(Item.Properties.class)
public class ItemPropertiesMixin implements FabricItem.Properties, ItemPropertiesAccess {
	@Final
	@Shadow
	@Mutable
	private DependantName<Item, Identifier> model;

	@Shadow
	private @Nullable ResourceKey<Item> id;

	/**
	 * The same field upstream's {@code FabricItem.Properties.modifyComponents} reads directly.
	 * {@code javap -p} on the deployed jar: {@code private DataComponentInitializers$Initializer<Item>
	 * componentInitializer;} - not final, which is what makes the write legal once shadowed.
	 */
	@Shadow
	private DataComponentInitializers.Initializer<Item> componentInitializer;

	@Override
	public Item.Properties modelId(Identifier modelId) {
		this.model = DependantName.fixed(modelId);
		return FabricItem.Properties.super.modelId(modelId);
	}

	@Override
	public @Nullable ResourceKey<Item> itemId() {
		return this.id;
	}

	@Override
	public DataComponentInitializers.Initializer<Item> forbric$componentInitializer() {
		return this.componentInitializer;
	}

	@Override
	public void forbric$componentInitializer(DataComponentInitializers.Initializer<Item> initializer) {
		this.componentInitializer = initializer;
	}
}
