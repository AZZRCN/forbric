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

package net.fabricmc.fabric.mixin.datagen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagBuilder;
import net.minecraft.tags.TagEntry;

import net.fabricmc.fabric.impl.datagen.ForcedTagEntry;
import net.fabricmc.fabric.impl.datagen.TagBuilderHooks;

/**
 * Injects {@link TagBuilderHooks} into {@link TagBuilder}.
 *
 * <p>This mixin was missing from this module, while the interface itself was present. The consequence was not a
 * missing class but a hard cast failure inside mods that legitimately use the Fabric API: PuzzlesLib builds a tag
 * with the datagen API and Fabric's own code does {@code (TagBuilderHooks) builder}, which threw
 * {@code ClassCastException: SortingTagBuilder cannot be cast to TagBuilderHooks} - measured 2026-11-21, and it
 * took reachbehind and iteminteractions down with it (both run through PuzzlesLib's ModConstructor).
 *
 * <p>An interface without its injection is worse than no interface at all: it compiles, ships, and only fails at
 * the cast.
 */
@Mixin(TagBuilder.class)
public abstract class TagBuilderMixin implements TagBuilderHooks {
	@Shadow
	public abstract TagBuilder add(TagEntry entry);

	@Unique
	private final List<TagEntry> remove = new ArrayList<>();
	@Unique
	private boolean replace = false;

	@Override
	public void fabric_setReplace(boolean replace) {
		this.replace = replace;
	}

	@Override
	public boolean fabric_isReplaced() {
		return this.replace;
	}

	@Override
	public void fabric_forceAddTag(Identifier tag) {
		this.add(new ForcedTagEntry(tag));
	}

	@Override
	public List<TagEntry> fabric_getRemove() {
		return Collections.unmodifiableList(remove);
	}

	@Override
	public void fabric_removeElement(Identifier id) {
		remove.add(TagEntry.element(id));
	}

	@Override
	public void fabric_removeTag(Identifier tag) {
		remove.add(TagEntry.tag(tag));
	}
}
