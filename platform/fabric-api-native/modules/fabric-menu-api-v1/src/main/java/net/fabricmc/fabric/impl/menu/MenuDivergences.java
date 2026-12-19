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

package net.fabricmc.fabric.impl.menu;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What this module does <b>not</b> reproduce, and what it refuses.
 *
 * <p>The honest answer for {@code fabric-menu-api-v1} is unusually short, and the reason is worth
 * stating where a reader will find it: all three of upstream's lost injectors were found on the host
 * with the same concept at the same moment, so <b>there are no refusals</b>. The two entries below
 * are not approximations of a lost hook — both are consequences of a host facility the module
 * deliberately leaves to the host, or of where a Fabric main entrypoint sits relative to NeoForge's
 * own registry window.
 *
 * <p>Nothing here is silent: the declarations are printed at install and the whole ledger is printed
 * again at JVM exit, so it appears in every captured run, and
 * {@code probe/run-native-fabric-e2e.ps1} collects those lines.
 */
public final class MenuDivergences {

	/**
	 * Divergences that hold from install onwards, with the mechanism and the exact observable
	 * consequence.
	 */
	private static final List<String> DECLARED = List.of(
			"registry-entry-added-event-late: RegistryEntryAddedCallback.event(registry) fires for entries added "
					+ "AFTER it is first called, and never for the entries NeoForge's own RegisterEvent added "
					+ "during P08. Mechanism: this type is now fabric-registry-sync-v0's real published type "
					+ "(this module declares that dependency; it used to ship a three-member borrow of it), and "
					+ "its event is driven by that module's MappedRegistryMixin.register injector, which creates "
					+ "the Event at RETURN of MappedRegistry's constructor and fires it at RETURN of register. "
					+ "Forbric runs a main entrypoint at P09 (measured order "
					+ "[P06, P07, P09, P10, P12, P13, P14]) while RegisterEvent is P08. Observable consequence, "
					+ "stated exactly: a mod that registered a menu type through NeoForge's registry events before "
					+ "P09 and then waited for this callback would never be told about it. NOTHING IN THIS MODULE "
					+ "DEPENDS ON THAT: upstream's own forEachEntry walks the registry first and registers the "
					+ "callback second, which is the order kept here, and RegistryEntryAddedCallback.allEntries "
					+ "does the same walk - so the codec table cyclopscore reads directly is filled at P09 from "
					+ "the registry, not from the callback.",
			"open-screen-plain-packet-suppressed: for an ExtendedMenuProvider this module drops the host's plain "
					+ "ClientboundOpenScreenPacket and sends fabric-menu-api-v1:open_screen after the host method "
					+ "returns. Mechanism: the client's handler for the plain packet calls "
					+ "MenuType.create(int, Inventory) - the method ExtendedMenuType overrides to throw - so "
					+ "leaving it on the wire would be a client-side exception for a menu that is behaving exactly "
					+ "as designed. Measured from the deployed bytecode: the two-argument openMenu sends the host's "
					+ "AdvancedOpenScreenPayload at offset 140 when the data writer produced bytes and the plain "
					+ "packet at offset 171 otherwise. Observable consequence, stated exactly: the host's "
					+ "AdvancedOpenScreenPayload branch is NOT touched, because that packet exists because the "
					+ "HOST gave a mod a way to write custom opening data and a mod that used the host's facility "
					+ "is entitled to the host's packet; a mod using Fabric's facility gets Fabric's packet.");

	/** The names this module has actually reported in this run. */
	private static final Set<String> reported = new LinkedHashSet<>();

	private MenuDivergences() {
	}

	public static List<String> declared() {
		return DECLARED;
	}

	/** What cannot be reproduced at all. Empty, and that is the module's result rather than an omission. */
	public static List<String> notReproduced() {
		return List.of();
	}

	public static List<String> all() {
		return new ArrayList<>(DECLARED);
	}

	public static synchronized void report(String name) {
		reported.add(name);
	}

	public static synchronized List<String> reported() {
		return new ArrayList<>(reported);
	}

	/** Called at install, once per declared divergence, so the log carries the whole ledger. */
	public static void reportDeclared() {
		for (String divergence : DECLARED) {
			report(divergence.substring(0, divergence.indexOf(':')));
			System.out.println("[Forbric] NATIVE-DIVERGENCE fabric-menu-api-v1 " + divergence);
		}

		// No refusals, and saying so in the log is the point: a reader must be able to tell "this module
		// refuses nothing" from "this module forgot to print its refusals". ContractCheck asserts the
		// declared lists are exactly what fabric.mod.json says, so an invented entry fails the build.
		System.out.println("[Forbric] NATIVE-REFUSAL fabric-menu-api-v1 (none): all three of upstream's lost"
				+ " injectors were found on the host with the same concept at the same moment - one OBSOLETED by"
				+ " MenuProvider.shouldTriggerClientSideContainerClosingOnOpen(), two REPRODUCED one overload up"
				+ " on openMenu(MenuProvider, Consumer) - so there is no member, event or hook this module fails"
				+ " to reproduce");
	}

	/** Printed at JVM exit, so the ledger survives however the process ends. */
	public static void printOnShutdown() {
		System.out.println("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-menu-api-v1 "
				+ DECLARED.size() + " declared divergence(s), 0 named refusal(s), reported=" + reported());
	}
}
