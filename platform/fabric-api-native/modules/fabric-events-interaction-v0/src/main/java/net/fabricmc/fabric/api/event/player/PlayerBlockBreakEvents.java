package net.fabricmc.fabric.api.event.player;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Server-side events triggered by block breaking.
 *
 * <h2>What is wired, and what is not — read this before registering</h2>
 * <b>{@link #BEFORE} and {@link #CANCELED} are wired. {@link #AFTER} is refused and registering on
 * it throws, by name.</b> That asymmetry is deliberate and is the honest answer for this module.
 *
 * <h3>{@code BEFORE} / {@code CANCELED} — wired, and why</h3>
 * NeoForge's {@code BreakBlockEvent} is posted from {@code ServerPlayerGameMode.destroyBlock}. On
 * Fabric, {@code BEFORE} is injected at the {@code Block.playerWillDestroy} call in that same
 * method, and {@code CANCELED} is fired by upstream's own code (not by a listener) whenever
 * {@code BEFORE} returns {@code false} — see {@code ServerPlayerGameModeMixin.breakBlock}, which
 * calls {@code CANCELED.invoker().onBlockBreakCanceled(...)} itself and then returns {@code false}.
 * This module reproduces that pairing exactly: when the {@code BEFORE} dispatch returns false, it
 * dispatches {@code CANCELED} with the same five arguments and cancels the host event.
 *
 * <p>The arguments are the same five values in both directions: the {@link Level}, the
 * {@link Player}, the {@link BlockPos}, the {@link BlockState} <b>before</b> the break, and the
 * {@link BlockEntity} that was present. The module reads the block entity from the level at the
 * time the event fires, because NeoForge's event does not carry it; that is the same object the
 * host's own {@code destroyBlock} local holds, since {@code destroyBlock} obtains it from
 * {@code this.level.getBlockEntity(pos)} and nothing between the two points removes it.
 *
 * <p>The one divergence, reported at runtime the first time the event fires: NeoForge posts
 * {@code BreakBlockEvent} <i>before</i> the {@code GameMasterBlock}, {@code blockActionRestricted},
 * {@code playerWillDestroy} and empty-handed-drop checks, and upstream's {@code BEFORE} injector
 * is after them. A listener therefore sees the block-entity and state of a break that the host may
 * still refuse, whereas on Fabric it would not have been asked. The module is a <b>superset</b>
 * here and says so.
 *
 * <h3>{@code AFTER} — refused</h3>
 * See the class Javadoc of the module's {@code NativeEventBindings}; the reason is stated in full
 * there and repeated in the exception a listener receives.
 */
public final class PlayerBlockBreakEvents {
	private PlayerBlockBreakEvents() { }

	/**
	 * Callback before a block is broken.
	 *
	 * <p>Only called on the server; however, updates are synced with the client.
	 *
	 * <p>If any listener cancels a block breaking action, that block breaking action is cancelled
	 * and the {@link #CANCELED} event is fired. Otherwise, the {@link #AFTER} event is fired —
	 * except that {@link #AFTER} is refused on this platform; see the class Javadoc.
	 */
	public static final Event<Before> BEFORE = EventFactory.createArrayBacked(Before.class,
			(listeners) -> (level, player, pos, state, entity) -> {
				for (Before event : listeners) {
					boolean result = event.beforeBlockBreak(level, player, pos, state, entity);

					if (!result) {
						return false;
					}
				}

				return true;
			}
	);

	/**
	 * Callback after a block is broken server side.
	 *
	 * <p><b>Wired 2026-10-24.</b> The refusal here used to say the anchor was gone: Fabric injects at the
	 * {@code Block.destroy(LevelAccessor, BlockPos, BlockState)} call inside
	 * {@code ServerPlayerGameMode.destroyBlock}, and NeoForge's patch moved that call into a new private
	 * {@code removeBlock(BlockPos, BlockState, boolean, ItemStack)} - both of which are true. What was wrong
	 * was the conclusion: the anchor is one method down, not gone, and {@code ServerPlayerGameModeMixin} now
	 * injects at it. The two {@code state} values line up as well - every call site in {@code destroyBlock}
	 * passes its {@code adjustedState} local as that parameter.
	 *
	 * <p><b>The one divergence:</b> upstream hands over the {@code blockEntity} local it captured before the
	 * break; {@code removeBlock} has no such local, so the entity is looked up with
	 * {@code level.getBlockEntity(pos)} at the same moment. For a block that has one that is the same
	 * instance, and the acceptance drive checks it rather than assuming it.
	 */
	public static final Event<After> AFTER = EventFactory.createArrayBacked(After.class,
			listeners -> (level, player, pos, state, blockEntity) -> {
				for (After event : listeners) {
					event.afterBlockBreak(level, player, pos, state, blockEntity);
				}
			});

	/**
	 * Callback when a block break has been cancelled.
	 *
	 * <p>Only called on the server. May be used to send packets to revert client-side block changes.
	 */
	public static final Event<Canceled> CANCELED = EventFactory.createArrayBacked(Canceled.class,
			(listeners) -> (level, player, pos, state, entity) -> {
				for (Canceled event : listeners) {
					event.onBlockBreakCanceled(level, player, pos, state, entity);
				}
			}
	);

	@FunctionalInterface
	public interface Before {
		/**
		 * Called before a block is broken and allows cancelling the block breaking.
		 *
		 * <p>Implementations should not modify the level or assume the block break has completed
		 * or failed.
		 *
		 * @param level the level in which the block is broken
		 * @param player the player breaking the block
		 * @param pos the position at which the block is broken
		 * @param state the block state <strong>before</strong> the block is broken
		 * @param blockEntity the block entity <strong>before</strong> the block is broken, can be
		 *                    {@code null}
		 * @return {@code false} to cancel the block breaking action, or {@code true} to pass to the
		 *         next listener
		 */
		boolean beforeBlockBreak(Level level, Player player, BlockPos pos, BlockState state, BlockEntity blockEntity);
	}

	@FunctionalInterface
	public interface After {
		/**
		 * Called after a block is successfully broken.
		 *
		 * @param level the level where the block was broken
		 * @param player the player who broke the block
		 * @param pos the position where the block was broken
		 * @param state the block state <strong>before</strong> the block was broken
		 * @param blockEntity the block entity of the broken block, can be {@code null}
		 */
		void afterBlockBreak(Level level, Player player, BlockPos pos, BlockState state, BlockEntity blockEntity);
	}

	@FunctionalInterface
	public interface Canceled {
		/**
		 * Called when a block break has been canceled.
		 *
		 * @param level the level where the block was going to be broken
		 * @param player the player who was going to break the block
		 * @param pos the position where the block was going to be broken
		 * @param state the block state of the block that was going to be broken
		 * @param blockEntity the block entity of the block that was going to be broken, can be
		 *                    {@code null}
		 */
		void onBlockBreakCanceled(Level level, Player player, BlockPos pos, BlockState state, BlockEntity blockEntity);
	}
}
