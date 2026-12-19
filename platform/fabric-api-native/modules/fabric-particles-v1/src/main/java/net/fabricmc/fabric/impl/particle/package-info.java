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
 * Forbric's native implementation of fabric-particles-v1's internal package.
 *
 * <p>Two of upstream's four types in this package are deliberately absent, and they are absent
 * together because they were the two halves of one mechanism the host already has:
 * {@code ExtendedBlockParticleOptionStreamCodec} and {@code ExtendedBlockParticleOptionSync}
 * (with its nested {@code DummyPayload}). See {@code module.json} → {@code host-already-provides}.
 */
package net.fabricmc.fabric.impl.particle;
