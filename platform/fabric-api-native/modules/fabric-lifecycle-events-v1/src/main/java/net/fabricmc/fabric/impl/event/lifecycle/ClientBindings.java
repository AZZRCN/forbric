package net.fabricmc.fabric.impl.event.lifecycle;

import java.util.LinkedHashSet;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientBlockEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;

/**
 * Wires the client-side Fabric lifecycle events onto the NeoForge event bus.
 *
 * <p><b>Reached only from {@link NativeBootstrap#installClient()}, which runs only when
 * {@code net.minecraft.client.Minecraft} is resolvable.</b> On a dedicated server this class is
 * never referenced, so the JVM never resolves it and never tries to load a client-only type. That
 * matters because {@code ClientTickEvent} and friends live in the client half of the NeoForge
 * universal jar, which is present in the merged game jar but genuinely absent from a dedicated
 * server install.
 *
 * <p>Client-inclusive measurement is what made this module's fatal-loss count what it is
 * ({@code fabric-lifecycle-events-v1}: 54 injectors, 2 LOST, measured client-inclusive in
 * {@code probe/analysis/BUNDLE_MEASUREMENT.txt}), so the client half is implemented rather than
 * skipped. It has, however, been exercised less than the server half: the acceptance harness for
 * this project runs a dedicated server, so the client bindings are compiled and their events are
 * ledgered, but their firing points are established from the deployed sources rather than from a
 * live client run. That limitation is stated in the module's evidence report rather than papered
 * over.
 */
final class ClientBindings {

	private static final Set<String> REPORTED = new LinkedHashSet<>();
	private static volatile boolean clientStartedFired;

	private ClientBindings() {
	}

	static void installClient() {
		NeoForge.EVENT_BUS.addListener(ClientTickEvent.Pre.class, event -> {
			NativeEventProbe.sourceFired("ClientTickEvents.START_CLIENT_TICK");
			ClientTickEventOwner.startTick();
			NativeEventProbe.dispatched("ClientTickEvents.START_CLIENT_TICK");

			if (!clientStartedFired) {
				clientStartedFired = true;
				// CLIENT_STARTED has no host event of its own; upstream fires it at the TAIL of
				// Minecraft.run() before the first tick, so the first Pre tick is the closest point
				// that is guaranteed to be after the client object is fully constructed.
				reportOnce("ClientLifecycleEvents.CLIENT_STARTED",
						"NeoForge has no client-started event; this fires on the first"
								+ " ClientTickEvent.Pre, which upstream's TAIL-of-run() injection precedes"
								+ " by at most one tick");
				ClientLifecycleOwner.clientStarted();
				NativeEventProbe.dispatched("ClientLifecycleEvents.CLIENT_STARTED");
			}
		});

		NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> {
			NativeEventProbe.sourceFired("ClientTickEvents.END_CLIENT_TICK");
			ClientTickEventOwner.endTick();
			NativeEventProbe.dispatched("ClientTickEvents.END_CLIENT_TICK");
		});

		NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingIn.class, event -> {
			NativeEventProbe.sourceFired("ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE");
			ClientLevel level = Minecraft.getInstance().level;

			if (level == null) {
				reportOnce("ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE",
						"NeoForge posted LoggingIn while Minecraft.level was still null, so"
								+ " AFTER_CLIENT_LEVEL_CHANGE was NOT fired for this connection;"
								+ " upstream fires it from the level-install packet handler where the"
								+ " level is already set");
				return;
			}

			ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.invoker().afterLevelChange(Minecraft.getInstance(), level);
			NativeEventProbe.dispatched("ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE");
		});

		NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class, event -> {
			NativeEventProbe.sourceFired("ClientLifecycleEvents.CLIENT_STOPPING");
			reportOnce("ClientLifecycleEvents.CLIENT_STOPPING",
					"NeoForge has no client-shutdown event, so this fires on ClientPlayerNetworkEvent.LoggingOut."
							+ " MEASURED on a live client: that event is posted only from Minecraft.disconnect"
							+ " (deployed patched source line 2188), which runs in three different situations, and"
							+ " only the second of them matches upstream's CLIENT_STOPPING. (1) A player leaving a"
							+ " world without quitting the client: extra, and the only case this string used to"
							+ " describe. (2) The client actually stopping, after the world has been left: this is"
							+ " the case upstream means. (3) BEFORE ANY WORLD HAS EVER BEEN ENTERED - a client"
							+ " shutdown from the title screen posts it too; measured, CLIENT_STOPPING first fired"
							+ " at client tick 77 while AFTER_CLIENT_LEVEL_CHANGE did not fire until tick 154. So a"
							+ " listener that treats CLIENT_STOPPING as \"a world ended\" is wrong in two of the"
							+ " three cases, and one of them is a client that never had a world");
			ClientLifecycleOwner.clientStopping();
			NativeEventProbe.dispatched("ClientLifecycleEvents.CLIENT_STOPPING");
		});

		NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, event -> {
			if (!(event.getLevel() instanceof ClientLevel level)) {
				return;
			}

			NativeEventProbe.sourceFired("ClientChunkEvents.CHUNK_LOAD");
			ClientChunkEvents.CHUNK_LOAD.invoker().onChunkLoad(level, event.getChunk());
			NativeEventProbe.dispatched("ClientChunkEvents.CHUNK_LOAD");
		});

		NeoForge.EVENT_BUS.addListener(ChunkEvent.Unload.class, event -> {
			if (!(event.getLevel() instanceof ClientLevel level)) {
				return;
			}

			NativeEventProbe.sourceFired("ClientChunkEvents.CHUNK_UNLOAD");
			ClientChunkEvents.CHUNK_UNLOAD.invoker().onChunkUnload(level, event.getChunk());
			NativeEventProbe.dispatched("ClientChunkEvents.CHUNK_UNLOAD");
		});

		NeoForge.EVENT_BUS.addListener(EntityJoinLevelEvent.class, event -> {
			if (!(event.getLevel() instanceof ClientLevel level)) {
				return;
			}

			NativeEventProbe.sourceFired("ClientEntityEvents.ENTITY_LOAD");
			ClientEntityEvents.ENTITY_LOAD.invoker().onLoad(event.getEntity(), level);
			NativeEventProbe.dispatched("ClientEntityEvents.ENTITY_LOAD");
		});

		NeoForge.EVENT_BUS.addListener(EntityLeaveLevelEvent.class, event -> {
			if (!(event.getLevel() instanceof ClientLevel level)) {
				return;
			}

			NativeEventProbe.sourceFired("ClientEntityEvents.ENTITY_UNLOAD");
			ClientEntityEvents.ENTITY_UNLOAD.invoker().onUnload(event.getEntity(), level);
			NativeEventProbe.dispatched("ClientEntityEvents.ENTITY_UNLOAD");
		});

		// ---- the block-entity UNLOAD hook -------------------------------------------------------
		//
		// The three firing points are in LevelChunk, which is a COMMON class, so the common mixin
		// cannot name ClientLevel. It hands the unload to ClientBlockEntityDispatcher, which names
		// no client type and defaults to a no-op; THIS is where the real receiver is installed,
		// because this class is only ever loaded on a client and the cast to ClientLevel is legal
		// here. Same seam, split so a dedicated server cannot resolve a client class.
		ClientBlockEntityDispatcher.installClient((blockEntity, level) -> {
			if (level instanceof ClientLevel clientLevel) {
				NativeEventProbe.sourceFired("ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD");
				ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD.invoker().onUnload(blockEntity, clientLevel);
				NativeEventProbe.dispatched("ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD");
			}
		});

		System.out.println("[Forbric] fabric-lifecycle-events-v1 native: client bindings installed;"
				+ " ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD hook installed="
				+ ClientBlockEntityDispatcher.isInstalled());
	}

	private static void reportOnce(String event, String detail) {
		if (REPORTED.add(event)) {
			System.out.println("[Forbric] NATIVE-EVENT-DIVERGENCE " + event + ": " + detail);
		}
	}

	/**
	 * Dispatch helpers kept in their own classes so that {@code ClientBindings} does not have to
	 * name {@code Minecraft} in a lambda body, and so the owner of the client instance is a single
	 * place.
	 */
	private static final class ClientTickEventOwner {
		static void startTick() {
			Minecraft client = Minecraft.getInstance();

			if (client != null) {
				net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.START_CLIENT_TICK
						.invoker().onStartTick(client);
			}
		}

		static void endTick() {
			Minecraft client = Minecraft.getInstance();

			if (client != null) {
				net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK
						.invoker().onEndTick(client);
			}
		}
	}

	private static final class ClientLifecycleOwner {
		static void clientStarted() {
			Minecraft client = Minecraft.getInstance();

			if (client != null) {
				ClientLifecycleEvents.CLIENT_STARTED.invoker().onClientStarted(client);
			}
		}

		static void clientStopping() {
			Minecraft client = Minecraft.getInstance();

			if (client != null) {
				ClientLifecycleEvents.CLIENT_STOPPING.invoker().onClientStopping(client);
			}
		}
	}
}
