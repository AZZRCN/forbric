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
 * Upstream's four client particle mixins, all four reproduced. Every one of them targets a
 * {@code net.minecraft.client.*} class, so the config that lists them puts them under Mixin's own
 * {@code client} key; on a dedicated server Mixin drops the whole list and no class in this package
 * is loaded.
 */
package net.fabricmc.fabric.mixin.client.particle;
