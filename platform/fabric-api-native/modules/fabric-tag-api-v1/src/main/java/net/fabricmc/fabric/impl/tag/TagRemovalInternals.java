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

package net.fabricmc.fabric.impl.tag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.tags.TagEntry;
import net.minecraft.tags.TagFile;

import net.fabricmc.fabric.api.tag.v1.FabricTagFile;

/**
 * The tag-entry-removal machinery, reduced to the ONE thing this host does not already do.
 *
 * <p>Upstream's version of this class also carried a {@code ScopedValue}, two {@code ThreadLocal}
 * maps and five methods that re-implemented tag-entry removal inside {@code TagLoader}. All of that
 * is OBSOLETED here: the deployed NeoForge 26.2 {@code TagLoader} already reads removals from the
 * third component of {@code TagFile}, already makes them optional, and already routes them to
 * {@code values::remove} in {@code tryBuildTag}. What the host does NOT do is answer to Fabric's
 * field name: the host's codec reads {@code "remove"}, Fabric's reads {@code "fabric:remove"}.
 * This class therefore supplies exactly that one missing name, merged into the host's own list, and
 * nothing else.
 */
public final class TagRemovalInternals {
	public static final String FABRIC_REMOVE_FIELD = "fabric:remove";

	private TagRemovalInternals() {
	}

	/**
	 * Wraps the DEPLOYED {@code TagFile.CODEC} so that it also understands {@code fabric:remove}.
	 *
	 * <p>The original codec keeps its own key ({@code "remove"}) and is decoded unchanged; the
	 * entries Fabric names are appended to the record's own removal list. Because the result is
	 * still a {@code TagFile} whose {@code remove()} is the host's own, everything downstream -
	 * {@code TagLoader.load}, {@code EntryWithSource.remove()}, {@code tryBuildTag} - sees one
	 * merged list and needs no further hook.
	 */
	public static Codec<TagFile> modifyTagFileCodec(Codec<TagFile> originalCodec) {
		return RecordCodecBuilder.create(i -> i.group(
				MapCodec.assumeMapUnsafe(originalCodec)
						.forGetter(Function.identity()),
				TagEntry.CODEC
						.listOf()
						.lenientOptionalFieldOf(FABRIC_REMOVE_FIELD, Collections.emptyList())
						.forGetter(FabricTagFile::remove)
		).apply(i, (tagFile, fabricRemove) -> {
			if (fabricRemove.isEmpty()) {
				return tagFile;
			}

			List<TagEntry> merged = new ArrayList<>(tagFile.remove().size() + fabricRemove.size());
			merged.addAll(tagFile.remove());
			merged.addAll(fabricRemove);
			return new TagFile(tagFile.entries(), tagFile.replace(), List.copyOf(merged));
		}));
	}
}
