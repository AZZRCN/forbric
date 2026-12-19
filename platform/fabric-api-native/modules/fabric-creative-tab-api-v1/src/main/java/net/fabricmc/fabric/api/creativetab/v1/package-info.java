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
 * The Fabric creative inventory API: custom creative mode tabs and the two events that let a mod
 * modify any tab's output.
 *
 * <p>A creative mode tab is an entry in {@code BuiltInRegistries.CREATIVE_MODE_TAB}; its contents
 * are produced on demand by its display-items generator. This API contributes two things:
 *
 * <ul>
 *   <li>{@link net.fabricmc.fabric.api.creativetab.v1.FabricCreativeModeTab#builder()} — a
 *       {@code CreativeModeTab.Builder} that requires a display name to be set before
 *       {@code build()}, and a {@code build()} that fails loudly when it was not.</li>
 *   <li>{@link net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents} — the per-tab
 *       {@code modifyOutputEvent(ResourceKey)} and the all-tabs {@code MODIFY_OUTPUT_ALL}, both
 *       fired after a tab's own generator has run and before its contents are handed to the
 *       screen.</li>
 * </ul>
 */
@NullMarked
package net.fabricmc.fabric.api.creativetab.v1;

import org.jspecify.annotations.NullMarked;
