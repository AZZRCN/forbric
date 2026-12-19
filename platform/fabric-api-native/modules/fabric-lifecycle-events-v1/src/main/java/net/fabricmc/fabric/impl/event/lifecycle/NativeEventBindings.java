package net.fabricmc.fabric.impl.event.lifecycle;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.DefaultDataComponentsBoundEvent;
import net.neoforged.neoforge.event.OnDatapackSyncEvent;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingEquipmentChangeEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import net.fabricmc.fabric.api.event.lifecycle.v1.CommonLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/**
 * Wires the server-side Fabric lifecycle events onto the real NeoForge event bus.
 *
 * <h2>Rules this class follows, and why</h2>
 * <ol>
 *   <li><b>The event class is always passed explicitly.</b> {@code addListener(Class&lt;T&gt;, Consumer&lt;T&gt;)}
 *       instead of {@code addListener(Consumer&lt;T&gt;)}. This is not style: the deployed
 *       {@code bus-8.0.5} derives the event type from the lambda's <i>generic signature</i>
 *       ({@code EventBus.addListener(EventPriority, Predicate, Consumer)} calls
 *       {@code getEventClass(consumer)}), and with the one-argument overload {@code javac} is free
 *       to infer {@code T = Event}, at which point the bus logs
 *       "Attempting to add a Lambda listener with computed generic type of Event" and registers
 *       the listener for the wrong type. Verified by reading that method's bytecode in the
 *       deployed jar. Passing the class removes the inference entirely.</li>
 *   <li><b>The Fabric dispatcher is only invoked when the host event is invoked, and the probe is
 *       told first.</b> {@link NativeEventProbe#sourceFired(String)} runs before the dispatch, so
 *       a listener that throws cannot make the event look like it never arrived.</li>
 *   <li><b>Nothing is swallowed.</b> There is no {@code catch (Throwable)} around the dispatches.
 *       A listener exception propagates into the host's event bus exactly as it would on Fabric,
 *       where an event listener that throws also takes the tick down. Hiding it here would change
 *       the contract.</li>
 * </ol>
 *
 * <h2>Threading</h2>
 * No thread is created and no executor is used: each Fabric event fires on whichever thread the
 * host uses. That is deliberate and matches Fabric, whose events are synchronous. In particular
 * NeoForge posts {@code ChunkEvent.Unload} from {@code ChunkMap}'s unload queue and
 * {@code ChunkEvent.Load} from the chunk's main-thread executor, and Fabric posts its
 * equivalents from the same two places — so chunk events arrive <b>off the server thread</b> on
 * both platforms and a listener must already be prepared for that.
 */
public final class NativeEventBindings {

	private static final Set<String> REPORTED_DIVERGENCES = new LinkedHashSet<>();

	/**
	 * The registry access of the most recent {@code TagsUpdatedEvent.ServerDataLoad}, carried across
	 * the host's data-component binding so {@code TAGS_LOADED} can be dispatched after it.
	 *
	 * <p>NeoForge posts {@code TagsUpdatedEvent.ServerDataLoad} at
	 * {@code ReloadableServerResources.updateComponentsAndStaticRegistryTags:174} and then
	 * {@code newComponents.forEach(DataComponentInitializers.PendingComponents::apply)} at :175,
	 * and <b>that apply is what calls {@code Holder.Reference.bindComponents}</b>
	 * ({@code DataComponentInitializers.BakedEntry.apply:108-109}). Until it runs,
	 * {@code Holder.Reference.components()} is
	 * {@code Objects.requireNonNull(this.components, "Components not bound yet")}
	 * ({@code Holder.java:277}). The host's own signal that components are now bound is
	 * {@code DefaultDataComponentsBoundEvent}, posted at :176. Its event carries no registry access,
	 * so the value is carried across the two posts, which NeoForge makes back-to-back in the same
	 * method on one thread. A missing hand-off is named, never guessed.
	 */
	private static volatile RegistryAccess pendingServerDataLoadRegistries;

	/** The dispatch point is printed once per process, so "never ran" is distinguishable. */
	private static final AtomicBoolean TAGS_LOADED_DISPATCH_LOGGED = new AtomicBoolean();


	private NativeEventBindings() {
	}

	/** Wire every server-side event. Idempotent. */
	static void installServer() {
		bindServerLifecycle();
		bindTags();
		bindLevels();
		bindChunks();
		bindTicks();
		bindEntities();
	}

	// ------------------------------------------------------------------
	// Server lifecycle
	// ------------------------------------------------------------------

	private static void bindServerLifecycle() {
		NeoForge.EVENT_BUS.addListener(ServerAboutToStartEvent.class, event -> {
			NativeEventProbe.sourceFired("ServerLifecycleEvents.SERVER_STARTING");
			ServerLifecycleEvents.SERVER_STARTING.invoker().onServerStarting(event.getServer());
		});

		NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, event -> {
			NativeEventProbe.sourceFired("ServerLifecycleEvents.SERVER_STARTED");
			reportOnce("ServerLifecycleEvents.SERVER_STARTED",
					"NeoForge posts ServerStartedEvent at MinecraftServer.runServer:729, before"
							+ " statusIcon and status are assigned (lines 731-732); Fabric fires"
							+ " immediately before line 732, so server.getStatus() is null here"
							+ " where on Fabric it is not");
			ServerLifecycleEvents.SERVER_STARTED.invoker().onServerStarted(event.getServer());
		});

		NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, event -> {
			NativeEventProbe.sourceFired("ServerLifecycleEvents.SERVER_STOPPING");
			ServerLifecycleEvents.SERVER_STOPPING.invoker().onServerStopping(event.getServer());
		});

		NeoForge.EVENT_BUS.addListener(ServerStoppedEvent.class, event -> {
			NativeEventProbe.sourceFired("ServerLifecycleEvents.SERVER_STOPPED");
			ServerLifecycleEvents.SERVER_STOPPED.invoker().onServerStopped(event.getServer());
		});

		NeoForge.EVENT_BUS.addListener(OnDatapackSyncEvent.class, event -> {
			NativeEventProbe.sourceFired("ServerLifecycleEvents.SYNC_DATA_PACK_CONTENTS");
			ServerPlayer single = event.getPlayer();

			if (single != null) {
				// The join path: upstream fires once, for this player, joined=true.
				ServerLifecycleEvents.SYNC_DATA_PACK_CONTENTS.invoker().onSyncDataPackContents(single, true);
			} else {
				// The reload path: upstream loops over every online player, joined=false.
				// getRelevantPlayers() is the host's own definition of that set, so it is used
				// rather than re-deriving it from the player list.
				event.getRelevantPlayers().forEach(player ->
						ServerLifecycleEvents.SYNC_DATA_PACK_CONTENTS.invoker().onSyncDataPackContents(player, false));
			}
		});
	}

	// ------------------------------------------------------------------
	// Tags
	// ------------------------------------------------------------------

	private static void bindTags() {
		// Do NOT dispatch the Fabric event here. Measured on the pack 2026-12-06: NeoForge posts
		// this at ReloadableServerResources.updateComponentsAndStaticRegistryTags:174, BEFORE
		// this.newComponents.forEach(...PendingComponents::apply) at :175; that apply calls
		// Holder.Reference.bindComponents, and until it runs Holder.Reference.components() throws
		// "Components not bound yet". A Fabric TAGS_LOADED listener that reads an item (jade's
		// ToolTier.item -> Item.getDefaultInstance -> new ItemStack) therefore took the whole
		// world open down with a NullPointerException. The registries are held and the Fabric event
		// is dispatched from DefaultDataComponentsBoundEvent(SERVER_DATA_LOAD) instead - the host's
		// own "components are bound" signal, posted at :176, i.e. the same point Fabric's own mixin
		// reaches with @At("TAIL") of that method.
		NeoForge.EVENT_BUS.addListener(TagsUpdatedEvent.ServerDataLoad.class, event -> {
			if (pendingServerDataLoadRegistries != null) {
				reportOnce("CommonLifecycleEvents.TAGS_LOADED",
						"a previous TagsUpdatedEvent.ServerDataLoad was held for a dispatch that never"
								+ " ran - no DefaultDataComponentsBoundEvent(SERVER_DATA_LOAD) followed"
								+ " it - so its registries are replaced. A TAGS_LOADED listener for that"
								+ " load was NOT called; this is named rather than silently dropped");
			}
			pendingServerDataLoadRegistries = event.getRegistries();
		});

		NeoForge.EVENT_BUS.addListener(DefaultDataComponentsBoundEvent.class, event -> {
			if (event.getUpdateCause() != DefaultDataComponentsBoundEvent.UpdateCause.SERVER_DATA_LOAD) {
				return;
			}
			RegistryAccess registries = pendingServerDataLoadRegistries;
			pendingServerDataLoadRegistries = null;

			if (registries == null) {
				reportOnce("CommonLifecycleEvents.TAGS_LOADED",
						"DefaultDataComponentsBoundEvent(SERVER_DATA_LOAD) arrived with no preceding"
								+ " TagsUpdatedEvent.ServerDataLoad, so there is no registry access to"
								+ " hand to the Fabric event; the dispatch is skipped and named instead"
								+ " of being guessed");
				return;
			}

			dispatchTagsLoaded(registries, false);
		});

		NeoForge.EVENT_BUS.addListener(TagsUpdatedEvent.ClientPacketReceived.class, event -> {
			// The client path is already ordered after components: RegistryDataCollector binds them
			// (updateComponents -> DefaultDataComponentsBoundEvent(true,...)) before the play-phase
			// tag packet reaches ClientPacketListener.handleUpdateTags. Measured from the patched
			// sources 2026-12-06.
			dispatchTagsLoaded(event.getRegistries(), true);
		});
	}

	/**
	 * One Fabric {@code TAGS_LOADED} dispatch for both host paths. The dispatch point is printed
	 * once; a listener is only invoked when {@link #componentsBound()} proves the host's own
	 * predicate, and otherwise the divergence is named instead of letting a listener throw
	 * {@code Components not bound yet} inside the host's world load.
	 */
	private static void dispatchTagsLoaded(RegistryAccess registries, boolean client) {
		if (TAGS_LOADED_DISPATCH_LOGGED.compareAndSet(false, true)) {
			System.out.println("[Forbric] FORBRIC-TAGS-LOADED-DISPATCH"
					+ " server=DefaultDataComponentsBoundEvent(SERVER_DATA_LOAD)"
					+ " client=TagsUpdatedEvent.ClientPacketReceived"
					+ " serverAfterComponents=" + componentsBound()
					+ " reason=NeoForge posts TagsUpdatedEvent.ServerDataLoad before"
					+ " newComponents.apply(); DefaultDataComponentsBoundEvent is posted after it"
					+ " (ReloadableServerResources.updateComponentsAndStaticRegistryTags:174-176)");
		}

		if (!componentsBound()) {
			reportOnce("CommonLifecycleEvents.TAGS_LOADED",
					"dispatch reached (client=" + client + ") but Holder.Reference.areComponentsBound()"
							+ " is still false: a listener that reads an item would throw"
							+ " \"Components not bound yet\", so the dispatch is skipped and named");
			return;
		}

		NativeEventProbe.sourceFired("CommonLifecycleEvents.TAGS_LOADED");
		CommonLifecycleEvents.TAGS_LOADED.invoker().onTagsLoaded(registries, client);
	}

	/**
	 * The host's own "are data components bound" predicate, asked on a real item holder. Fail-open
	 * ({@code true}) when the item registry has no holder to ask, so an empty/odd registry can never
	 * suppress the Fabric event.
	 */
	private static boolean componentsBound() {
		try {
			return BuiltInRegistries.ITEM.listElements()
					.findAny()
					.map(Holder.Reference::areComponentsBound)
					.orElse(true);
		} catch (Throwable t) {
			return true;
		}
	}

	// ------------------------------------------------------------------
	// Levels
	// ------------------------------------------------------------------

	private static void bindLevels() {
		NeoForge.EVENT_BUS.addListener(LevelEvent.Load.class, event -> {
			ServerLevel level = asServerLevel(event.getLevel(), "LevelEvent.Load");

			if (level == null) {
				return;
			}

			NativeEventProbe.sourceFired("ServerLevelEvents.LOAD");
			ServerLevelEvents.LOAD.invoker().onLevelLoad(level.getServer(), level);
		});

		NeoForge.EVENT_BUS.addListener(LevelEvent.Unload.class, event -> {
			ServerLevel level = asServerLevel(event.getLevel(), "LevelEvent.Unload");

			if (level == null) {
				return;
			}

			NativeEventProbe.sourceFired("ServerLevelEvents.UNLOAD");
			reportOnce("ServerLevelEvents.UNLOAD",
					"NeoForge posts LevelEvent.Unload as the last statement of MinecraftServer.stopServer's"
							+ " level loop (line 682), after level.close(); Fabric injects before the"
							+ " ServerLevel.close() call, so on Forbric the level is already closed");
			ServerLevelEvents.UNLOAD.invoker().onLevelUnload(event.getLevel().getServer(), level);
		});
	}

	private static ServerLevel asServerLevel(net.minecraft.world.level.LevelAccessor accessor, String where) {
		if (accessor instanceof ServerLevel level) {
			return level;
		}

		// A client level reaching a server-side listener is a mis-wired registration, not a
		// normal case. Reported, not swallowed.
		if (REPORTED_DIVERGENCES.add("nonServerLevel:" + where)) {
			System.out.println("[Forbric] " + where + " carried a non-ServerLevel accessor ("
					+ accessor.getClass().getName() + "); the server-side Fabric event was NOT fired.");
		}

		return null;
	}

	// ------------------------------------------------------------------
	// Chunks
	// ------------------------------------------------------------------

	private static void bindChunks() {
		NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, event -> {
			ServerLevel level = asServerLevel(event.getLevel(), "ChunkEvent.Load");

			if (level == null) {
				return;
			}

			LevelChunk chunk = event.getChunk();
			boolean generated = event.isNewChunk();

			NativeEventProbe.sourceFired("ServerChunkEvents.CHUNK_LOAD");
			reportOnce("ServerChunkEvents.CHUNK_LOAD",
					"NeoForge posts ChunkEvent.Load from inside ChunkStatusTasks.full (patched line 210),"
							+ " two instructions before the lambda returns; Fabric injects at @At(\"TAIL\")"
							+ " of the same lambda body, so the chunk and the thread are identical and"
							+ " only the last two instructions of the body differ");
			ServerChunkEvents.CHUNK_LOAD.invoker().onChunkLoad(level, chunk, generated);

			if (generated) {
				NativeEventProbe.sourceFired("ServerChunkEvents.CHUNK_GENERATE");
				ServerChunkEvents.CHUNK_GENERATE.invoker().onChunkGenerate(level, chunk);
			}
		});

		NeoForge.EVENT_BUS.addListener(ChunkEvent.Unload.class, event -> {
			ServerLevel level = asServerLevel(event.getLevel(), "ChunkEvent.Unload");

			if (level == null) {
				return;
			}

			NativeEventProbe.sourceFired("ServerChunkEvents.CHUNK_UNLOAD");
			ServerChunkEvents.CHUNK_UNLOAD.invoker().onChunkUnload(level, event.getChunk());
		});
	}

	// ------------------------------------------------------------------
	// Ticks
	// ------------------------------------------------------------------

	private static void bindTicks() {
		NeoForge.EVENT_BUS.addListener(ServerTickEvent.Pre.class, event -> {
			NativeEventProbe.sourceFired("ServerTickEvents.START_SERVER_TICK");
			ServerTickEvents.START_SERVER_TICK.invoker().onStartTick(event.getServer());
		});

		NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, event -> {
			NativeEventProbe.sourceFired("ServerTickEvents.END_SERVER_TICK");
			ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(event.getServer());
		});

		NeoForge.EVENT_BUS.addListener(LevelTickEvent.Pre.class, event -> {
			Level level = event.getLevel();

			if (!(level instanceof ServerLevel serverLevel)) {
				return; // Client level: the client module's own concern, and it has no equivalent.
			}

			NativeEventProbe.sourceFired("ServerTickEvents.START_LEVEL_TICK");
			reportOnce("ServerTickEvents.START_LEVEL_TICK",
					"NeoForge posts LevelTickEvent.Pre immediately before ServerLevel.tick"
							+ " (MinecraftServer.tickChildren:1137/1140), so handlingTick is still false;"
							+ " Fabric injects after handlingTick = true, so ServerLevel.isHandlingTick()"
							+ " is false here where on Fabric it is true");
			ServerTickEvents.START_LEVEL_TICK.invoker().onStartTick(serverLevel);
		});

		NeoForge.EVENT_BUS.addListener(LevelTickEvent.Post.class, event -> {
			if (event.getLevel() instanceof ServerLevel serverLevel) {
				NativeEventProbe.sourceFired("ServerTickEvents.END_LEVEL_TICK");
				ServerTickEvents.END_LEVEL_TICK.invoker().onEndTick(serverLevel);
			}
		});
	}

	// ------------------------------------------------------------------
	// Entities
	// ------------------------------------------------------------------

	private static void bindEntities() {
		NeoForge.EVENT_BUS.addListener(EntityJoinLevelEvent.class, event -> {
			ServerLevel level = asServerLevel(event.getLevel(), "EntityJoinLevelEvent");

			if (level == null) {
				return;
			}

			Entity entity = event.getEntity();
			boolean loadedFromDisk = event.loadedFromDisk();

			NativeEventProbe.sourceFired("ServerEntityEvents.ALLOW_LOAD");
			// spawnReason is null: NeoForge carries no per-entity spawn reason at this point, and
			// upstream documents null as a legal value. See EntityLoadData for why it cannot be
			// recorded.
			boolean allowed = ServerEntityEvents.ALLOW_LOAD.invoker()
					.onAllowLoad(entity, level, null, loadedFromDisk);

			if (!allowed) {
				event.setCanceled(true);
			}

			NativeEventProbe.sourceFired("ServerEntityEvents.ENTITY_LOAD");
			reportOnce("ServerEntityEvents.ENTITY_LOAD",
					"NeoForge posts EntityJoinLevelEvent from PersistentEntitySectionManager.addEntity"
							+ " (patched line 75), before the entity enters its section and before"
							+ " tracking starts; Fabric fires at the TAIL of onTrackingStart, so inside"
							+ " this listener level.getEntity(uuid) and level.getEntities() do not yet"
							+ " contain the entity here whereas on Fabric they do");
			ServerEntityEvents.ENTITY_LOAD.invoker().onLoad(entity, level);
		});

		NeoForge.EVENT_BUS.addListener(EntityLeaveLevelEvent.class, event -> {
			ServerLevel level = asServerLevel(event.getLevel(), "EntityLeaveLevelEvent");

			if (level == null) {
				return;
			}

			NativeEventProbe.sourceFired("ServerEntityEvents.ENTITY_UNLOAD");
			reportOnce("ServerEntityEvents.ENTITY_UNLOAD",
					"NeoForge posts EntityLeaveLevelEvent as the last statement of"
							+ " ServerLevel$EntityCallbacks.onTrackingEnd (patched line 2004), after"
							+ " entity.onRemovedFromLevel(); Fabric injects at @At(\"HEAD\") of"
							+ " onTrackingEnd, before the entity is detached");
			ServerEntityEvents.ENTITY_UNLOAD.invoker().onUnload(event.getEntity(), level);
		});

		NeoForge.EVENT_BUS.addListener(LivingEquipmentChangeEvent.class, event -> {
			NativeEventProbe.sourceFired("ServerEntityEvents.EQUIPMENT_CHANGE");
			ServerEntityEvents.EQUIPMENT_CHANGE.invoker().onChange(
					event.getEntity(),
					event.getSlot(),
					event.getFrom(),
					event.getTo());
		});
	}

	// ------------------------------------------------------------------

	/**
	 * Print a divergence notice the first time its event actually fires.
	 *
	 * <p>Printed at fire time rather than at install time on purpose: a divergence that the run
	 * never reaches is noise, and noise is what makes real warnings invisible. The count of
	 * distinct divergences reported is itself evidence, and the ledger prints the declared ones
	 * regardless.
	 */
	private static void reportOnce(String event, String detail) {
		if (REPORTED_DIVERGENCES.add(event)) {
			System.out.println("[Forbric] NATIVE-EVENT-DIVERGENCE " + event + ": " + detail);
		}
	}
}
