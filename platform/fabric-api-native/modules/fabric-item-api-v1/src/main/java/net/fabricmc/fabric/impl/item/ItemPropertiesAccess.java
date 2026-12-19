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

import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.world.item.Item;

/**
 * The field the class tweaker makes {@code accessible} for upstream's {@code FabricItem.Properties},
 * reached through a mixin instead of named directly.
 *
 * <p>Upstream's {@code FabricItem.Properties.modifyComponents} reads and writes
 * {@code Item$Properties.componentInitializer} as a field. Fabric compiles that because Loom applies
 * a class tweaker's {@code accessible} directives to the Minecraft jar it compiles against; Forbric
 * compiles against the deployed patched jar as it ships, where the field is still
 * {@code private DataComponentInitializers$Initializer<Item>} ({@code javap -p}). Forbric's own
 * class-tweaker translation does make it public <em>at runtime</em>, but javac never sees that.
 *
 * <p>Shadowing it from a mixin needs no access at all, so this interface is the compile-time seam:
 * {@code fabric-item-api-v1} still ships the same {@code accessible} directive upstream does, and the
 * module simply does not require it in order to build. The behaviour is identical - one
 * {@code getfield}/{@code putfield} either way.
 */
public interface ItemPropertiesAccess {
	DataComponentInitializers.Initializer<Item> forbric$componentInitializer();

	void forbric$componentInitializer(DataComponentInitializers.Initializer<Item> initializer);
}
