package net.fabricmc.fabric.api.block;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.player.AttackBlockCallback;

/**
 * Convenience interface for blocks which listen to "break interactions" (left-click).
 *
 * <h2>How this module honours it</h2>
 * This interface has no machinery of its own: upstream's {@code InteractionEventsRouter} — the
 * module's {@code main} entrypoint — registers a listener on {@link AttackBlockCallback} that
 * checks whether the block state, or the block, implements this interface, calls
 * {@link #onAttackInteraction}, and returns {@link net.minecraft.world.InteractionResult#FAIL} if
 * it returned {@code true}. This module registers the same listener from its own entrypoint, so
 * the behaviour is reproduced rather than re-described.
 *
 * <p>Because {@link AttackBlockCallback} fires from {@code LeftClickBlock} on this platform, the
 * router listener inherits that event's documented superset property; see
 * {@code AttackBlockCallback}.
 *
 * @deprecated Use {@link AttackBlockCallback} instead and check for the block. This gives more
 *             control over the different cancellation outcomes.
 */
@Deprecated
public interface BlockAttackInteractionAware {
	/**
	 * @return True if the block accepted the player and it should no longer be processed.
	 */
	boolean onAttackInteraction(BlockState state, Level level, BlockPos pos, Player player, InteractionHand hand, Direction direction);
}
