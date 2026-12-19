package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client block-entity lifecycle events.
 *
 * <h2>Both events are wired, from the same {@code LevelChunk} instructions as the server side</h2>
 * Upstream fires from {@code LevelChunkMixin}'s client variant on
 * {@code LevelChunk.setBlockEntity}/{@code getBlockEntity}/{@code removeBlockEntity} — the same
 * three instruction sites as the server, guarded by {@code getLevel() instanceof ClientLevel}.
 * NeoForge 26.2.0.88 has no block-entity event on either side (measured: the deployed universal
 * jar contains exactly one class under {@code net/neoforged/neoforge/event/} whose name mentions
 * block entities, {@code BlockEntityTypeAddBlocksEvent}, a registry event), so both halves come from
 * the mixin.
 *
 * <h2>Why the client half is not simply a {@code ClientLevel} guard in the common mixin</h2>
 * The unload sites are in {@code LevelChunk}, a COMMON class, and naming {@code ClientLevel} from a
 * common mixin makes a dedicated server try to load a client class. The module therefore splits the
 * side decision: the common {@code LevelChunkMixin} routes to
 * {@code ClientBlockEntityDispatcher} when {@code level.isClientSide()}, that dispatcher names no
 * client type and defaults to a no-op, and the real receiver - where the {@code ClientLevel} cast
 * lives - is installed by {@code ClientBindings.installClient()}, which only runs on a client. The
 * LOAD half is a client-only mixin for the same reason.
 *
 * <p>Coverage: the same THREE unload instructions the server half reports, so a block entity that is
 * replaced ({@code setBlockEntity}), removed ({@code removeBlockEntity}) or discarded by
 * {@code getBlockEntity}'s stale-entry {@code Map.remove} is reported on the client too. The
 * {@code getBlockEntity} discard site carries the server half's single {@code @Redirect}, extended to
 * both sides rather than duplicated - Mixin permits one redirect per instruction.
 */
public final class ClientBlockEntityEvents {
	private ClientBlockEntityEvents() {
	}

	/**
	 * Called when a BlockEntity is loaded into a ClientLevel.
	 *
	 * <p>When this event is called, the block entity is already in the level. However, its data
	 * might not be loaded yet, so don't rely on it.
	 */
	public static final Event<Load> BLOCK_ENTITY_LOAD = EventFactory.createArrayBacked(Load.class,
			listeners -> (blockEntity, level) -> {
				for (Load listener : listeners) {
					listener.onLoad(blockEntity, level);
				}
			});

	/**
	 * Called when a BlockEntity is about to be unloaded from a ClientLevel.
	 *
	 * <p>When this event is called, the block entity is still present on the level: the dispatcher
	 * runs at the same instruction the server event runs at, before the entry is dropped from the
	 * chunk's map or marked removed.
	 */
	public static final Event<Unload> BLOCK_ENTITY_UNLOAD = EventFactory.createArrayBacked(Unload.class,
			listeners -> (blockEntity, level) -> {
				for (Unload listener : listeners) {
					listener.onUnload(blockEntity, level);
				}
			});

	@FunctionalInterface
	public interface Load {
		void onLoad(BlockEntity blockEntity, ClientLevel level);
	}

	@FunctionalInterface
	public interface Unload {
		void onUnload(BlockEntity blockEntity, ClientLevel level);
	}
}
