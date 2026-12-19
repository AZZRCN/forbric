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

package net.fabricmc.fabric.impl.client.renderer;

import org.jspecify.annotations.Nullable;

import net.minecraft.client.gui.components.debug.DebugEntryCategory;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;

/**
 * Upstream's client entrypoint. It exists for one thing: an F3 debug line naming the active
 * renderer.
 *
 * <h2>What is REFUSED here, by name, and why</h2>
 *
 * <p>Upstream's whole body is a static initialiser:
 * {@code DebugScreenEntries.register(Identifier, new ActiveRendererDebugOverlayEntry())}. That call
 * is <b>refused</b>, and the refusal is printed at install and at every client start rather than
 * being left as a silently empty method.
 *
 * <p>The reason is a mechanism replacement, measured from the deployed jar:
 * <ul>
 *   <li>the deployed {@code net.minecraft.client.gui.components.debug.DebugScreenEntries} has
 *       <b>no public {@code register}</b> at all - {@code javap} shows only {@code allEntries()},
 *       {@code getEntry(Identifier)}, the {@code PROFILES} field and a package-private
 *       {@code registerModdedDebugEntries()};</li>
 *   <li>NeoForge replaced it with a different abstraction: {@code registerModdedDebugEntries()}
 *       constructs {@code net.neoforged.neoforge.client.event.RegisterDebugEntriesEvent} and posts
 *       it with {@code net.neoforged.fml.ModLoader.postEvent} (<code>javap -p -c</code>), and that
 *       event implements {@code net.neoforged.fml.event.IModBusEvent};</li>
 *   <li>Forbric has <b>no mod-event-bus facility</b>: measured, {@code getModEventBus},
 *       {@code IModBusEvent} and {@code ModLoader.} occur <b>zero</b> times under
 *       {@code platform/neoforge/src}. Every native module binds on {@code NeoForge.EVENT_BUS},
 *       which is the game bus. Reaching {@code RegisterDebugEntriesEvent} would mean a module
 *       linking FML's mod-bus API, which is host territory the module contract keeps out
 *       (README section 2).</li>
 * </ul>
 *
 * <p>What is <b>not</b> claimed: that this is unreachable in principle. It is unreachable
 * <em>without new host-side infrastructure</em>, and the thing it costs is one F3 line. Nothing in
 * FRAPI's published surface and nothing Sodium uses depends on it, so the honest answer is to
 * refuse it by name instead of writing into {@code allEntries()} - a public map whose write would
 * skip the profile bookkeeping {@code register()} performs, which is exactly the kind of
 * look-alike this project refuses.
 */
public class DebugOverlayClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		System.out.println("[Forbric] NATIVE-REFUSAL fabric-renderer-api-v1 debug-entry-registration: "
				+ "upstream registers an F3 debug entry by calling DebugScreenEntries.register(Identifier, "
				+ "DebugScreenEntry) in a static initialiser, and the deployed DebugScreenEntries has no "
				+ "public register. NeoForge replaced it with "
				+ "net.neoforged.neoforge.client.event.RegisterDebugEntriesEvent, an IModBusEvent on FML's "
				+ "mod event bus, and Forbric has no mod-event-bus facility (0 occurrences of getModEventBus/"
				+ "IModBusEvent/ModLoader. under platform/neoforge/src). The active-renderer F3 line is "
				+ "therefore NOT registered. This touches no member of "
				+ "net.fabricmc.fabric.api.client.renderer.v1.* and nothing Sodium uses.");
	}

	/** Upstream's debug entry, kept so the refusal is a statement about the REGISTRATION and not the class. */
	private static class ActiveRendererDebugOverlayEntry implements DebugScreenEntry {
		@Override
		public void display(DebugScreenDisplayer lines, @Nullable Level level, @Nullable LevelChunk clientChunk, @Nullable LevelChunk chunk) {
			lines.addLine("[Fabric] Active renderer: " + Renderer.get().getClass().getSimpleName());
		}

		@Override
		public boolean isAllowed(boolean reducedDebugInfo) {
			return true;
		}

		@Override
		public DebugEntryCategory category() {
			return DebugEntryCategory.SCREEN_TEXT;
		}
	}
}

