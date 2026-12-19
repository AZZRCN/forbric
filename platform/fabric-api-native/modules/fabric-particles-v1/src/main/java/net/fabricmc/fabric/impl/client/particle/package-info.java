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
 * Forbric's native implementation of fabric-particles-v1's client-internal package.
 *
 * <p>{@code ExtendedBlockParticleOptionSyncClient} is deliberately absent: it existed only to make
 * the server's {@code canSend} check true for the module's own sync channel, and the host's own
 * connection-aware {@code BlockParticleOption.streamCodec} has replaced that channel entirely. See
 * {@code module.json} → {@code host-already-provides}.
 */
package net.fabricmc.fabric.impl.client.particle;
