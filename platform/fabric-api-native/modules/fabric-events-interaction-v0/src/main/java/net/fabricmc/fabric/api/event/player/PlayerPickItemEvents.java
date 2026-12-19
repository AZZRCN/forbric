package net.fabricmc.fabric.api.event.player;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events triggered by server players requesting to pick items from the level.
 *
 * <h2>Both constants fire from a @Redirect on the host handler</h2>
 * <b>This paragraph used to say both events were refused. That stopped being true when they were
 * implemented, and the stale text stayed in the source afterwards - found 2026-10-30 while chasing a
 * c2me failure. The wiring below was verified by disassembling the deployed jar with javap.</b>
 *
 * <p>{@link #BLOCK} redirects {@code BlockState.getCloneItemStack(BlockPos, LevelReader, boolean, Player)}
 * inside {@code ServerGamePacketListenerImpl.handlePickItemFromBlock} - the FOUR-argument overload,
 * because NeoForge's patch replaced the three-argument call that upstream's injector targets.
 *
 * <p>{@link #ENTITY} redirects {@code Entity.getPickResult()} inside {@code handlePickItemFromEntity}.
 * That method returns early twice before the redirected call:
 * <pre>
 *   Entity entity = level.getEntityOrPart(packet.id());
 *   if (entity == null) return;                                      // 1
 *   if (!player.isWithinEntityInteractionRange(entity, 3.0)) return;  // 2
 *   ItemStack stack = entity.getPickResult();                        // the @Redirect
 * </pre>
 * So the event fires only when the SERVER can resolve that entity id and sees the player within three
 * blocks AT THE MOMENT THE PACKET IS HANDLED, which is a later tick than the moment a client probe can
 * measure. Under c2me a pick sent at 1.02 blocks client-side and 1.09 server-side still produced no
 * event (probe/evidence/CORPUS-COMBINATION-2026-10-30.md), so the remaining explanation is that one of
 * those two returns is taken on the handling tick.
 *
 * <p>Both handlers keep the includeData divergence: a @Redirect sees only its own call's arguments, so
 * {@code onPickItemFromEntity} is invoked with {@code false}.
 */
public final class PlayerPickItemEvents {
	private PlayerPickItemEvents() { }

	/** Refused; see the class Javadoc. */
	public static final Event<PlayerPickItemEvents.PickItemFromBlock> BLOCK = EventFactory.createArrayBacked(
			PlayerPickItemEvents.PickItemFromBlock.class,
			listeners -> (player, pos, state, includeData) -> {
				for (PlayerPickItemEvents.PickItemFromBlock listener : listeners) {
					ItemStack stack = listener.onPickItemFromBlock(player, pos, state, includeData);

					if (stack != null) {
						return stack;
					}
				}

				return null;
			});

	/** Refused; see the class Javadoc. */
	public static final Event<PlayerPickItemEvents.PickItemFromEntity> ENTITY = EventFactory.createArrayBacked(
			PlayerPickItemEvents.PickItemFromEntity.class,
			listeners -> (player, entity, includeData) -> {
				for (PlayerPickItemEvents.PickItemFromEntity listener : listeners) {
					ItemStack stack = listener.onPickItemFromEntity(player, entity, includeData);

					if (stack != null) {
						return stack;
					}
				}

				return null;
			});

	@FunctionalInterface
	public interface PickItemFromBlock {
		/**
		 * Determines the pick item stack to give to a player that is attempting to pick an item
		 * from a block.
		 *
		 * @param player the player attempting to pick an item from a block
		 * @param pos the position of the block being picked from
		 * @param state the state of the block being picked from
		 * @param requestIncludeData whether the client has requested additional data to be included
		 *                           in the picked item stack
		 * @return a pick item stack to give to the player, or {@code null} if the default pick item
		 *         stack should be given
		 */
		ItemStack onPickItemFromBlock(ServerPlayer player, BlockPos pos, BlockState state, boolean requestIncludeData);
	}

	@FunctionalInterface
	public interface PickItemFromEntity {
		/**
		 * Determines the pick item stack to give to a player that is attempting to pick an item
		 * from an entity.
		 *
		 * @param player the player attempting to pick an item from an entity
		 * @param entity the entity being picked from
		 * @param requestIncludeData whether the client has requested additional data to be included
		 *                           in the picked item stack; unused in vanilla
		 * @return a pick item stack to give to the player, or {@code null} if the default pick item
		 *         stack should be given
		 */
		ItemStack onPickItemFromEntity(ServerPlayer player, Entity entity, boolean requestIncludeData);
	}
}
