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

package net.fabricmc.fabric.mixin.tag;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.serialization.Codec;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.tags.TagFile;

import net.fabricmc.fabric.impl.tag.TagRemovalInternals;

/**
 * Teaches the deployed {@code TagFile.CODEC} Fabric's {@code fabric:remove} key.
 *
 * <p>This mixin is upstream's {@code TagFileMixin} REDUCED, and the reduction is the whole point:
 * the deployed {@code net.minecraft.tags.TagFile} is already a three-component record
 * {@code (List<TagEntry> entries, boolean replace, List<TagEntry> remove)} whose {@code remove()}
 * accessor and {@code "remove"} codec field NeoForge 26.2 added itself. Upstream's mixin declares
 * {@code @Unique private List<TagEntry> remove = Collections.emptyList()} and overrides
 * {@code remove()} - and BOTH of those would now collide with the target: a duplicate field name
 * with the record's own {@code remove}, and a method that the record already declares. Neither is
 * shipped here. The interface injection in the class tweaker supplies {@link
 * net.fabricmc.fabric.api.tag.v1.FabricTagFile}, and the record's own accessor satisfies it.
 */
@Mixin(TagFile.class)
class TagFileMixin {
	@ModifyExpressionValue(method = "<clinit>", at = @At(value = "INVOKE", target = "Lcom/mojang/serialization/codecs/RecordCodecBuilder;create(Ljava/util/function/Function;)Lcom/mojang/serialization/Codec;"))
	private static Codec<TagFile> modifyCodec(Codec<TagFile> original) {
		return TagRemovalInternals.modifyTagFileCodec(original);
	}
}
