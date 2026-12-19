package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.players.PlayerList;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Server lifecycle events.
 *
 * <h2>Wiring, and where it is exact</h2>
 * Every mapping below was read off the <b>deployed</b> patched sources
 * ({@code minecraft-patched-26.2.0.88-sources.jar}) and the deployed host
 * ({@code neoforge-26.2.0.88-universal.jar}), not off a clone:
 *
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge event</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #SERVER_STARTING}</td><td>{@code ServerAboutToStartEvent}</td>
 *       <td>{@code DedicatedServer.initServer:246} / {@code IntegratedServer.initServer:106},
 *       immediately before {@code loadLevel()}</td><td><b>yes</b>, in the property a listener
 *       can observe: no level exists yet</td></tr>
 *   <tr><td>{@link #SERVER_STARTED}</td><td>{@code ServerStartedEvent}</td>
 *       <td>{@code MinecraftServer.runServer:729}, right after {@code initServer()}</td>
 *       <td><b>no</b> - see below</td></tr>
 *   <tr><td>{@link #SERVER_STOPPING}</td><td>{@code ServerStoppingEvent}</td>
 *       <td>{@code MinecraftServer.runServer:787}, on leaving the main loop</td><td>yes</td></tr>
 *   <tr><td>{@link #SERVER_STOPPED}</td><td>{@code ServerStoppedEvent}</td>
 *       <td>{@code MinecraftServer.runServer:809}, after {@code stopServer()}</td>
 *       <td>yes</td></tr>
 *   <tr><td>{@link #SYNC_DATA_PACK_CONTENTS}</td><td>{@code OnDatapackSyncEvent}</td>
 *       <td>{@code PlayerList.placeNewPlayer:191} and {@code PlayerList.reloadResources:876}</td>
 *       <td><b>yes</b></td></tr>
 *   <tr><td>{@link #START_DATA_PACK_RELOAD}, {@link #END_DATA_PACK_RELOAD}</td>
 *       <td>none &mdash; a <b>method-level</b> hook instead</td>
 *       <td>{@code MinecraftServerMixin}, {@code @At("HEAD")} / {@code @At("TAIL")} of
 *       {@code MinecraftServer.reloadResources}</td><td><b>yes</b> - see below</td></tr>
 *   <tr><td>{@link #BEFORE_SAVE}, {@link #AFTER_SAVE}</td><td>none</td><td>-</td>
 *       <td><b>not wired</b></td></tr>
 * </table>
 *
 * <h2>The data-pack reload pair: a method hook, not a host event</h2>
 * {@link #START_DATA_PACK_RELOAD} and {@link #END_DATA_PACK_RELOAD} used to be refused here with the
 * reason "NeoForge 26.2.0.88 has no event at the head of {@code MinecraftServer.reloadResources}".
 * That measurement was correct and the conclusion drawn from it was not.
 *
 * <p><b>What was measured on 2026-10-23, and why it changed the verdict.</b> The refusal was about
 * the absence of a <i>NeoForge event</i>. It was silently read as the absence of a <i>firing
 * point</i>, and those are different questions. The firing point is a method, and the method is on
 * the deployed jar:
 *
 * <pre>{@code
 * $ javap -p -classpath minecraft-patched-26.2.0.88.jar net.minecraft.server.MinecraftServer
 *   public java.util.concurrent.CompletableFuture<java.lang.Void> reloadResources(java.util.Collection<java.lang.String>);
 * }</pre>
 *
 * <p>and upstream Fabric reaches exactly that method with a mixin of its own
 * ({@code net.fabricmc.fabric.mixin.event.lifecycle.MinecraftServerMixin}, lines 100-112 of the
 * deployed Fabric API source): {@code @Inject(method = "reloadResources", at = @At("HEAD"))} and
 * {@code @At("TAIL")}. This module now ships that pair as its first mixin, which is the same
 * correction {@code fabric-entity-events-v1} made for its two refused events on the same day: "the
 * host has no event for this moment" is a reason to add a mixin, not a reason to refuse. See
 * {@code probe/evidence/R2-LEVELEVENTS-MOBMIXIN-2026-10-23.md} for that precedent and for the
 * narrowing of the "this module ships no mixin" design rule it required.
 *
 * <p><b>The two events are exact, in the properties a listener can observe.</b> Both fire from the
 * same method, at the same instructions, and are handed the same resource manager as on Fabric:
 * <ul>
 *   <li>{@code HEAD} runs before the future is created, i.e. before any pack is opened; the
 *       resource manager read there is {@code this.resources.resourceManager()}, the manager in use
 *       <i>before</i> the reload, which is what upstream passes.</li>
 *   <li>{@code TAIL} attaches to the returned future with {@code handleAsync(..., server)}, so the
 *       listener runs on the server thread after the whole chain has finished, and {@code success}
 *       is {@code throwable == null} for that chain. The deployed source assigns the new manager at
 *       {@code MinecraftServer.java:1581} ({@code this.resources = newResources;}, inside
 *       {@code thenAcceptAsync}), so a listener sees the <b>new</b> manager on success and the
 *       previous one on failure &mdash; identical to upstream, because the read is deferred inside
 *       the same {@code handleAsync} callback on the same field rather than captured early.</li>
 * </ul>
 *
 * <p>The one deliberate divergence from upstream's file is one added statement per handler: a call
 * to this module's own probe before the dispatch, so the ledger counts a reload that actually
 * happened. Upstream has no probe; without it these two names would sit in the wired ledger with a
 * source-fire count that could never become non-zero, which is indistinguishable from a dead
 * injector &mdash; the exact ambiguity {@code NativeEventProbe} exists to remove.
 *
 * <h2>{@link #SERVER_STARTED} is NOT the same moment</h2>
 * Upstream fires at
 * {@code @At("INVOKE", target = "MinecraftServer;buildServerStatus()Lnet/minecraft/network/protocol/status/ServerStatus;", ordinal = 0)}
 * in {@code runServer}. In the deployed patched source the only {@code buildServerStatus()}
 * call in that method is line 732, so upstream fires <b>immediately before line 732 and
 * therefore after line 731</b>. NeoForge posts {@code ServerStartedEvent} at line 729, i.e.
 * <b>before both</b> {@code this.statusIcon = ...} (731) and {@code this.status = ...} (732).
 *
 * <p>What that costs a listener: on Fabric, {@code server.getStatus()} already returns the
 * real status when {@code SERVER_STARTED} fires; on Forbric it does not. This is a genuine
 * observable difference and it is <b>reported at runtime</b> (once, when this event is first
 * wired) rather than being quietly accepted.
 *
 * <h2>{@link #SYNC_DATA_PACK_CONTENTS} was checked twice, because it looks wrong</h2>
 * Upstream fires from {@code PlayerList.placeNewPlayer} at
 * {@code @At("NEW", target = "ClientboundUpdateRecipesPacket")} and from
 * {@code PlayerList.reloadResources} at {@code @At("INVOKE", target = "ClientboundUpdateTagsPacket.<init>")}.
 * NeoForge posts {@code OnDatapackSyncEvent} at the head of those two methods' sync sections —
 * line 191 and line 876 — which is the same instruction region: before the tag/recipe packets
 * are constructed. The {@code joined} flag is exactly "a player was passed", because
 * {@code reloadResources} passes {@code null}. Verified from the source lines quoted above.
 *
 * <h2>Not wired at all: what happens when a mod listens</h2>
 * For an event NeoForge has no firing point for, {@link Event#register(Object)} <b>throws</b>
 * naming the event and the reason. It does not accept the listener and never call it, which is
 * the failure mode this project exists to prevent. See
 * {@link UnwiredEvent}.
 */
public final class ServerLifecycleEvents {
	private ServerLifecycleEvents() {
	}

	/**
	 * Called when a Minecraft server is starting.
	 *
	 * <p>This occurs before the {@link PlayerList player list} and any levels are loaded.
	 */
	public static final Event<ServerStarting> SERVER_STARTING = EventFactory.createArrayBacked(ServerStarting.class, callbacks -> server -> {
		for (ServerStarting callback : callbacks) {
			callback.onServerStarting(server);
		}
	});

	/**
	 * Called when a Minecraft server has started and is about to tick for the first time.
	 *
	 * <p>At this stage, all levels are live.
	 *
	 * <p>See the class Javadoc: on Forbric this fires before the server status is built, whereas
	 * upstream fires after it.
	 */
	public static final Event<ServerStarted> SERVER_STARTED = EventFactory.createArrayBacked(ServerStarted.class, callbacks -> server -> {
		for (ServerStarted callback : callbacks) {
			callback.onServerStarted(server);
		}
	});

	/**
	 * Called when a Minecraft server has started shutting down. This occurs before the server's
	 * network channel is closed and before any players are disconnected.
	 *
	 * <p>For example, an integrated server will begin stopping, but its client may continue to
	 * run.
	 *
	 * <p>All levels are still present and can be modified.
	 */
	public static final Event<ServerStopping> SERVER_STOPPING = EventFactory.createArrayBacked(ServerStopping.class, callbacks -> server -> {
		for (ServerStopping callback : callbacks) {
			callback.onServerStopping(server);
		}
	});

	/**
	 * Called when a Minecraft server has stopped. All levels have been closed and all
	 * (block)entities and players have been unloaded.
	 *
	 * <p>For a dedicated server, this is the last event called.
	 */
	public static final Event<ServerStopped> SERVER_STOPPED = EventFactory.createArrayBacked(ServerStopped.class, callbacks -> server -> {
		for (ServerStopped callback : callbacks) {
			callback.onServerStopped(server);
		}
	});

	/**
	 * Called when a Minecraft server is about to send tag and recipe data to a player.
	 *
	 * <p>Wired to {@code OnDatapackSyncEvent}. Exactly one call per player arrives, matching
	 * upstream: the join path passes the player ({@code joined = true}) and the reload path
	 * passes {@code null} once ({@code joined = false}), which this implementation fans out to
	 * every online player — the same set upstream loops over.
	 *
	 * @see SyncDataPackContents
	 */
	public static final Event<SyncDataPackContents> SYNC_DATA_PACK_CONTENTS = EventFactory.createArrayBacked(SyncDataPackContents.class, callbacks -> (player, joined) -> {
		for (SyncDataPackContents callback : callbacks) {
			callback.onSyncDataPackContents(player, joined);
		}
	});

	/**
	 * Called before a Minecraft server reloads data packs.
	 *
	 * <p>Wired from {@code @At("HEAD")} of {@code MinecraftServer.reloadResources}, which is where
	 * upstream fires it. The resource manager passed is the one in use before the reload.
	 *
	 * <p>Was refused until 2026-10-23 with the reason "no NeoForge event at the head of
	 * MinecraftServer.reloadResources". The measurement behind that reason still holds; what was
	 * wrong was treating "no host event" as "no firing point". The firing point is a method, and
	 * {@code javap} shows it on the deployed jar:
	 * {@code public java.util.concurrent.CompletableFuture<java.lang.Void> reloadResources(java.util.Collection<java.lang.String>);}.
	 * See the class Javadoc for the full account and for the one statement this module adds to
	 * upstream's handler.
	 */
	public static final Event<StartDataPackReload> START_DATA_PACK_RELOAD = EventFactory.createArrayBacked(StartDataPackReload.class, callbacks -> (server, resourceManager) -> {
		for (StartDataPackReload callback : callbacks) {
			callback.startDataPackReload(server, resourceManager);
		}
	});

	/**
	 * Called after a Minecraft server has reloaded data packs.
	 *
	 * <p>If reloading data packs was unsuccessful, the current data packs will be kept, and
	 * {@code success} is {@code false}.
	 *
	 * <p>Wired from {@code @At("TAIL")} of {@code MinecraftServer.reloadResources} and reported on
	 * that method's returned future, which is where upstream fires it. On success the resource
	 * manager passed is the newly installed one (assigned at {@code MinecraftServer.java:1581});
	 * on failure it is the previous one, because that assignment never runs. Same as upstream.
	 *
	 * <p>Was refused until 2026-10-23 on the grounds that {@code TagsUpdatedEvent} fires
	 * <i>during</i> the reload rather than after it and carries neither the success flag nor the
	 * resource manager. That is still true of {@code TagsUpdatedEvent} &mdash; which is why the hook
	 * is the method and not that event. See {@link #START_DATA_PACK_RELOAD} and the class Javadoc.
	 */
	public static final Event<EndDataPackReload> END_DATA_PACK_RELOAD = EventFactory.createArrayBacked(EndDataPackReload.class, callbacks -> (server, resourceManager, success) -> {
		for (EndDataPackReload callback : callbacks) {
			callback.endDataPackReload(server, resourceManager, success);
		}
	});

	/**
	 * Called before a Minecraft server begins saving data.
	 *
	 * <p><b>Wired 2026-10-24, through a mixin rather than a host event.</b> NeoForge still has no event
	 * around {@code MinecraftServer.saveAllChunks}, and {@code LevelEvent.Save} is per level and fires
	 * inside {@code ServerLevel.save} - a different granularity and a different moment. What was wrong
	 * before was the conclusion drawn from that: it is a fact about <i>events</i>, not about
	 * reachability. {@code javap} shows {@code public boolean saveAllChunks(boolean, boolean, boolean)},
	 * so {@code MinecraftServerMixin} - which this module already ships for the data-pack reload pair -
	 * hooks its HEAD and its RETURN.
	 *
	 * <p>The third argument is NeoForge's {@code forced} flag, which upstream calls {@code force}:
	 * "whether servers that have save-off set should save".
	 */
	public static final Event<BeforeSave> BEFORE_SAVE = EventFactory.createArrayBacked(BeforeSave.class,
			listeners -> (server, flush, force) -> {
				for (BeforeSave listener : listeners) {
					listener.onBeforeSave(server, flush, force);
				}
			});

	/**
	 * Called after a Minecraft server finishes saving data.
	 *
	 * <p>Wired at the RETURN of the same method; see {@link #BEFORE_SAVE}.
	 */
	public static final Event<AfterSave> AFTER_SAVE = EventFactory.createArrayBacked(AfterSave.class,
			listeners -> (server, flush, force) -> {
				for (AfterSave listener : listeners) {
					listener.onAfterSave(server, flush, force);
				}
			});

	@FunctionalInterface
	public interface ServerStarting {
		void onServerStarting(MinecraftServer server);
	}

	@FunctionalInterface
	public interface ServerStarted {
		void onServerStarted(MinecraftServer server);
	}

	@FunctionalInterface
	public interface ServerStopping {
		void onServerStopping(MinecraftServer server);
	}

	@FunctionalInterface
	public interface ServerStopped {
		void onServerStopped(MinecraftServer server);
	}

	@FunctionalInterface
	public interface SyncDataPackContents {
		/**
		 * Called right before tags and recipes are sent to a player, either because the player
		 * joined, or because the server reloaded resources. The server resource manager is
		 * up-to-date when this is called.
		 *
		 * @param player Player to which the data is being sent.
		 * @param joined True if the player is joining the server, false if the server finished a
		 *               successful resource reload.
		 */
		void onSyncDataPackContents(ServerPlayer player, boolean joined);
	}

	@FunctionalInterface
	public interface StartDataPackReload {
		void startDataPackReload(MinecraftServer server, CloseableResourceManager resourceManager);
	}

	@FunctionalInterface
	public interface EndDataPackReload {
		/**
		 * Called after data packs on a Minecraft server have been reloaded.
		 *
		 * <p>If the reload was not successful, the old data packs will be kept.
		 *
		 * @param server the server
		 * @param resourceManager the resource manager
		 * @param success if the reload was successful
		 */
		void endDataPackReload(MinecraftServer server, CloseableResourceManager resourceManager, boolean success);
	}

	@FunctionalInterface
	public interface BeforeSave {
		/**
		 * Called before a Minecraft server begins saving data.
		 *
		 * @param server the server
		 * @param flush is true when all chunks are being written to disk, server will likely
		 *              freeze during this time
		 * @param force whether servers that have save-off set should save
		 */
		void onBeforeSave(MinecraftServer server, boolean flush, boolean force);
	}

	@FunctionalInterface
	public interface AfterSave {
		/**
		 * Called after a Minecraft server finishes saving data.
		 *
		 * @param server the server
		 * @param flush is true when all chunks are being written to disk, server will likely
		 *              freeze during this time
		 * @param force whether servers that have save-off set should save
		 */
		void onAfterSave(MinecraftServer server, boolean flush, boolean force);
	}
}
