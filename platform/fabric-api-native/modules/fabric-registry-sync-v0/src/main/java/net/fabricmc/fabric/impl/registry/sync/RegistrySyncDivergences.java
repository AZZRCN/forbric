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

package net.fabricmc.fabric.impl.registry.sync;

import java.util.List;

/**
 * Every semantic this module does NOT reproduce, one name per entry, printed at install and in a
 * {@code NATIVE-DIVERGENCE-LEDGER} line at the end of the same install.
 *
 * <p>Two kinds live here, kept apart on purpose, because they are different claims:
 *
 * <ul>
 *   <li>{@link #REFUSALS} — a member, hook or moment this module does not reproduce at all. A mod
 *       that needs one of them does not get a wrong answer: it gets no answer, and the reason is
 *       printed. These are the module's {@code not-reproduced} list.</li>
 *   <li>{@link #DIVERGENCES} — something this module DOES do, whose result differs from upstream's
 *       in a stated way.</li>
 * </ul>
 */
public final class RegistrySyncDivergences {
	private RegistrySyncDivergences() {
	}

	/**
	 * The module's refusals, by name.
	 *
	 * <p><b>{@code registry-sync-server-transport}.</b> Upstream arms the whole server-to-client
	 * registry sync from
	 * {@code ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.register(RegistrySyncManager::configureClient)}.
	 * That constant is refused on this host, by name, by {@code fabric-networking-api-v1}: it is a
	 * {@code NetworkingUnwiredEvent} whose {@code register} throws, so no listener can ever be
	 * attached to it. The refusal is not an omission by that module and it is not repaired here.
	 *
	 * <p><b>What is therefore NOT done.</b> The dedicated server never sends
	 * {@code fabric:registry/sync}; the client never calls
	 * {@code RemappableRegistry.remap(..., REMOTE)}; and no raw-id remap happens on a real
	 * connection. A mod that relies on Fabric's raw id assignments matching between a server and a
	 * client gets none of that, and gets no error either — which is exactly why this is a refusal
	 * rather than a best effort. Everything else this module publishes is unaffected: the attributes,
	 * the two events, {@code addAlias}, the dynamic-registry API and the remap implementation itself
	 * are all live and are driven by this module's guard.
	 *
	 * <p><b>What is measured about the gap, and what is not claimed.</b> This host does sync
	 * registry <i>contents</i>: vanilla's {@code SynchronizeRegistriesTask} and NeoForge's
	 * {@code RegistryManager.generateRegistryPackets(boolean)} /
	 * {@code FrozenRegistrySyncStartPayload} / {@code FrozenRegistrySyncCompletedPayload} all exist in
	 * the deployed jars, and NeoForge additionally refuses a connection whose mod set differs. That is
	 * a different mechanism from Fabric's raw-id remap and this module does <b>not</b> claim the two
	 * are equivalent; the claim made here is only that this module sends nothing.
	 *
	 * <p>One reason recorded by {@code fabric-networking-api-v1} is measurably wrong, and the
	 * correction is recorded rather than repeated: that module says
	 * {@code RegisterConfigurationTasksEvent} "is not per connection". Measured with
	 * {@code javap -p -c} of the deployed {@code ServerConfigurationPacketListenerImpl}, a
	 * {@code RegisterConfigurationTasksEvent} is constructed with
	 * {@code ServerConfigurationPacketListener} — the per-connection listener — and posted with
	 * {@code ModLoader.postEventWithReturn}. It IS per connection. What is true, and what actually
	 * blocks this module, is that it is dispatched on FML's <b>mod event bus</b>, for which this
	 * platform has no facility: every module here binds on {@code NeoForge.EVENT_BUS}, and
	 * {@code IModBusEvent} / {@code ModLoader.} occur zero times under {@code platform/neoforge/src}.
	 */
	public static final List<String> REFUSALS = List.of(
			"registry-sync-server-transport"
	);

	/**
	 * Divergences that ARE reported at runtime, by name.
	 */
	public static final List<String> DIVERGENCES = List.of(
			"registry-list-merged-not-replaced",
			"registry-sync-incompatible-client-brand-unknown"
	);

	/** The reason text for one named refusal, printed beside it. */
	public static String refusalReason(String name) {
		if ("registry-sync-server-transport".equals(name)) {
			return "the whole server-to-client raw-id sync is NOT armed:"
					+ " RegistrySyncManager.configureClient is never called, so the server never sends"
					+ " fabric:registry/sync and the client never remaps. The reason is NOT that"
					+ " BEFORE_CONFIGURE refuses registration - that stopped being true on 2026-10-24, when"
					+ " fabric-networking-api-v1 wired the configuration events; this module's own guard now"
					+ " asserts that registration SUCCEEDS and goes red if it ever refuses again. What is"
					+ " missing is the hook that performs the sync: NeoForge dispatches per-connection"
					+ " configuration work through RegisterConfigurationTasksEvent on FML's mod event bus, for"
					+ " which this platform has no facility (no module here has a mod event bus; IModBusEvent"
					+ " and ModLoader occur zero times under platform/neoforge/src). Nothing is approximated in"
					+ " its place.";
		}

		return "(no reason recorded)";
	}

	/** The reason text for one named runtime-reported divergence, printed beside it. */
	public static String divergenceReason(String name) {
		if ("registry-list-merged-not-replaced".equals(name)) {
			return "WorldLoaderMixin and RegistryPatchGeneratorMixin ADD Fabric's registered dynamic registries to"
					+ " the list the host was already using, instead of REPLACING that list with Fabric's"
					+ " bootstrapping registries as upstream does. Measured reason: both host call sites now read"
					+ " DataPackRegistriesHooks, whose DATA_PACK_REGISTRIES is constructed as"
					+ " new ArrayList<>(RegistryDataLoader.WORLDGEN_REGISTRIES) and then takes NeoForge's own"
					+ " RegisterDataPackRegistryEvent additions (javap -p -c of neoforge-26.2.0.88-universal.jar),"
					+ " so upstream's replacement would silently drop every NeoForge-registered data-pack registry.";
		}

		if ("registry-sync-incompatible-client-brand-unknown".equals(name)) {
			return "the message sent to a client that cannot receive fabric:registry/sync cannot name a client"
					+ " brand. Upstream asks ServerNetworkingImpl.getAddon(handler).getClientBrand() and prints"
					+ " 'Fabric API' for the brand 'fabric'; this host has no client-brand accessor on"
					+ " ServerConfigurationPacketListenerImpl at all (measured: the class and its superclass declare"
					+ " none), so the brand is null and upstream's null/default branch is the one taken. The branch is"
					+ " reachable only when a client lacks this module, which cannot happen on a Forbric client.";
		}

		return "(no reason recorded)";
	}
}
