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

/**
 * The Fabric Tag API for working with {@linkplain net.minecraft.tags.TagKey tags}.
 *
 * <h2>Aliasing tags</h2>
 * <dfn>Tag alias groups</dfn> are lists of tags that refer to the same set of registry entries.
 * The contained tags will be linked together and get the combined set of entries
 * of all the aliased tags in a group.
 *
 * <p>Tag alias groups can be defined in data packs in the {@code data/<mod namespace>/fabric/tag_alias/<registry>}
 * directory. {@code <registry>} is the path of the registry's ID, prefixed with {@code <registry's namespace>/} if it's
 * not {@value net.minecraft.resources.Identifier#DEFAULT_NAMESPACE}. For example, an alias group for block tags would be placed
 * in {@code data/<mod namespace>/fabric/tag_alias/block/}.
 *
 * <p>The JSON format of tag alias groups is an object with a {@code tags} list. The list contains plain tag IDs with
 * no {@code #} prefix.
 *
 * <p>If multiple tag alias groups include a tag, the groups will be combined and each tag will be an alias
 * for the same contents.
 *
 * <h2>Removing entries from tags</h2>
 * <dfn>Tag entry removals</dfn> may be used to remove entries from a tag.
 *
 * <p>All tag files contain an additional field: {@code fabric:remove} which is an array of entries
 * you wish to remove, following the same syntax as the {@code values} field.
 */
@NullMarked
package net.fabricmc.fabric.api.tag.v1;

import org.jspecify.annotations.NullMarked;
