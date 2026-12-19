package net.fabricmc.fabric.impl.event.lifecycle;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * The common half of {@code ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD}.
 *
 * <h2>Why this class exists instead of a direct call</h2>
 * The unload sites are in {@code LevelChunk}, which is a COMMON class, and this module's three
 * {@code LevelChunkMixin} handlers run on both sides. The Fabric event they must reach on the client,
 * {@code ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD}, takes a {@code ClientLevel} - a client-only
 * type. Naming it from the common mixin would make a dedicated server try to load
 * {@code net.minecraft.client.multiplayer.ClientLevel}, which the run logs as
 * {@code NeoForgeDevDistCleaner: Attempted to load class ... which is not present on the dedicated
 * server} and which is exactly why this module keeps its client mixin in a separate config.
 *
 * <p>So the common mixin calls THIS class, which names no client type at all: an interface over
 * {@code BlockEntity} and the common {@code Level}, plus one volatile hook. On a dedicated server
 * nothing ever installs the hook, it stays the no-op, and the client event is never touched. On a
 * client, {@code ClientBindings.installClient()} - the module's existing client-only entry point,
 * where the {@code ClientLevel} cast already lives - installs the real dispatch.
 *
 * <h2>Why the default is a no-op rather than null</h2>
 * A null check on every unload would be a second thing to get right, and the no-op keeps the
 * dispatch unconditional. The hook is volatile because it is written from the client entrypoint and
 * read from whatever thread the game replaces a block on; the write happens before any world exists,
 * but the field is read on the render thread and a data race here would be a silently missing event.
 */
public final class ClientBlockEntityDispatcher {
	/** The client-side receiver: called with the block entity that is about to leave the chunk. */
	@FunctionalInterface
	public interface Unload {
		void onUnload(BlockEntity blockEntity, Level level);
	}

	private static final Unload NO_OP = (blockEntity, level) -> { };

	private static volatile Unload unload = NO_OP;

	private ClientBlockEntityDispatcher() {
	}

	/**
	 * Installs the real client dispatch. Called once, from
	 * {@code ClientBindings.installClient()}, which only runs when the client classes exist.
	 *
	 * @param hook the client receiver, or {@code null} to go back to the no-op
	 */
	public static void installClient(Unload hook) {
		unload = hook == null ? NO_OP : hook;
	}

	/** Whether a real client receiver has been installed. Used by the client bindings' own report. */
	public static boolean isInstalled() {
		return unload != NO_OP;
	}

	/**
	 * Hands one unload to the installed receiver, or does nothing on a dedicated server.
	 *
	 * @param blockEntity the entity that is leaving the chunk; never {@code null} at the call sites
	 * @param level       the chunk's level, which is a {@code ClientLevel} exactly when the receiver
	 *                    installed by {@code ClientBindings} is reachable
	 */
	public static void onUnload(BlockEntity blockEntity, Level level) {
		unload.onUnload(blockEntity, level);
	}
}
