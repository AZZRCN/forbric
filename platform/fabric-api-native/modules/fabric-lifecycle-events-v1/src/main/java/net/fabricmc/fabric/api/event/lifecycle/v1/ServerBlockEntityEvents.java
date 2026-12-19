package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Block-entity lifecycle events on the server.
 *
 * <h2>Both events are unwired, and this is the module's biggest honest gap</h2>
 * Upstream fires these from {@code LevelChunkMixin} on three very specific instruction sites:
 *
 * <ul>
 *   <li>{@code LevelChunk.setBlockEntity}, on the {@code Map.put} that replaces a block entity
 *       ({@code @ModifyExpressionValue}) — {@code BLOCK_ENTITY_LOAD};</li>
 *   <li>{@code LevelChunk.setBlockEntity}, after {@code BlockEntity.setRemoved()} on the previous
 *       entry — {@code BLOCK_ENTITY_UNLOAD};</li>
 *   <li>{@code LevelChunk.getBlockEntity}, on the {@code Map.remove} inside the slice that
 *       begins at {@code createBlockEntity} — {@code BLOCK_ENTITY_UNLOAD} for the lazily-created
 *       case. <b>This is one of the two injectors the repo's own measurement found LOST against
 *       NeoForge-patched Minecraft</b> ({@code LevelChunk.getBlockEntity} &lt;- {@code Map.remove};
 *       {@code probe/evidence/BUNDLE_MEASUREMENT.txt}, {@code fabric-lifecycle-events-v1},
 *       {@code LOST 2}) — so this module genuinely must be native; and</li>
 *   <li>{@code LevelChunk.removeBlockEntity}, before {@code setRemoved()} —
 *       {@code BLOCK_ENTITY_UNLOAD} for the explicit-removal case.</li>
 * </ul>
 *
 * <p>NeoForge 26.2.0.88 has <b>no block-entity load/unload event at all</b>. Measured, not
 * assumed: the whole {@code net/neoforged/neoforge/event/} tree in the deployed universal jar
 * contains exactly one class whose name mentions block entities,
 * {@code BlockEntityTypeAddBlocksEvent}, which is a registry event.
 *
 * <p>The tempting approximation is "fire {@code BLOCK_ENTITY_LOAD} for every block entity in a
 * chunk when {@code ChunkEvent.Load} fires, and {@code BLOCK_ENTITY_UNLOAD} for every block
 * entity in the chunk when {@code ChunkEvent.Unload} fires". It is genuinely tempting, because
 * upstream's own {@code LifecycleEventsImpl} already does a version of it for the unload side.
 * It is still wrong, and wrong in the specific way this project is built to refuse:
 *
 * <ul>
 *   <li>a chunk load would report <b>every</b> block entity in the chunk as freshly loaded,
 *       including ones a listener had already been told about — {@code BLOCK_ENTITY_LOAD}'s
 *       upstream contract is "the block entity was <i>actually changed</i>", and upstream
 *       guards on {@code blockEntity != removedBlockEntity} precisely to avoid the duplicate;</li>
 *   <li>a listener that tracks block entities in a set would receive each one many times and
 *       would have no way to distinguish a real load from the chunk-level sweep;</li>
 *   <li>the resource/timing guarantees differ: upstream reports a block entity load at the
 *       instant the level's map is written, not at chunk granularity, and reports the unload
 *       while the block entity is still present in the chunk.</li>
 * </ul>
 *
 * <p>So both are {@link UnwiredEvent}: registering a listener throws, naming the event and the
 * missing host facility. A mod that subscribes to a Fabric event which cannot fire must find out
 * at startup, not by watching its feature not work.
 */
public final class ServerBlockEntityEvents {
	private ServerBlockEntityEvents() {
	}

	/**
	 * Called when a BlockEntity is loaded into a ServerLevel.
	 *
	 * <p>When this event is called, the block entity is already in the level. However, its data
	 * might not be loaded yet, so don't rely on it.
	 *
	 * <p><b>Not wired.</b> See the class Javadoc. Listening to this event throws.
	 */
	public static final Event<Load> BLOCK_ENTITY_LOAD = EventFactory.createArrayBacked(Load.class,
			listeners -> (blockEntity, level) -> {
				for (Load listener : listeners) {
					listener.onLoad(blockEntity, level);
				}
			});

	/**
	 * Called when a BlockEntity is about to be unloaded from a ServerLevel.
	 *
	 * <p>When this event is called, the block entity is still present on the level.
	 *
	 * <p><b>Not wired.</b> See the class Javadoc. Listening to this event throws.
	 */
	public static final Event<Unload> BLOCK_ENTITY_UNLOAD = EventFactory.createArrayBacked(Unload.class,
			listeners -> (blockEntity, level) -> {
				for (Unload listener : listeners) {
					listener.onUnload(blockEntity, level);
				}
			});

	@FunctionalInterface
	public interface Load {
		void onLoad(BlockEntity blockEntity, ServerLevel level);
	}

	@FunctionalInterface
	public interface Unload {
		void onUnload(BlockEntity blockEntity, ServerLevel level);
	}
}
