package net.fabricmc.fabric.impl.event.interaction;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.block.state.BlockState;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.block.BlockAttackInteractionAware;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;

/**
 * Upstream's own {@code main} entrypoint, reproduced.
 *
 * <h2>What it does, and why it is reproduced rather than folded into the module's bootstrap</h2>
 * Two pieces of behaviour in Fabric API are <b>not</b> part of any callback a mod registers — they
 * are listeners this module registers <i>for itself</i>, on behalf of the deprecated
 * {@link BlockAttackInteractionAware} interface and on behalf of vanilla's own redstone update
 * semantics. A native implementation that shipped the events but not these two listeners would
 * look complete and behave differently, so they are here with upstream's own class name and its
 * own package, and the module's bootstrap drives it.
 *
 * <p>Both listen to events that this module already wires, so their firing points and divergences
 * are the ones documented on {@link AttackBlockCallback} and {@link PlayerBlockBreakEvents}.
 */
public class InteractionEventsRouter implements ModInitializer {

	@Override
	public void onInitialize() {
		install();
	}

	/** Register the two listeners. Separate from {@code onInitialize} so it can be called once, explicitly. */
	static void install() {
		AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) -> {
			BlockState state = level.getBlockState(pos);

			if (state instanceof BlockAttackInteractionAware aware) {
				if (aware.onAttackInteraction(state, level, pos, player, hand, direction)) {
					return InteractionResult.FAIL;
				}
			} else if (state.getBlock() instanceof BlockAttackInteractionAware aware) {
				if (aware.onAttackInteraction(state, level, pos, player, hand, direction)) {
					return InteractionResult.FAIL;
				}
			}

			return InteractionResult.PASS;
		});

		/*
		 * This code is for telling the client that the block wasn't actually broken.
		 * This covers a 3x3 area due to how vanilla redstone handles updates, as it considers
		 * important functions like quasi-connectivity and redstone dust logic.
		 */
		PlayerBlockBreakEvents.CANCELED.register((level, player, pos, state, blockEntity) -> {
			BlockPos cornerPos = pos.offset(-1, -1, -1);

			for (int x = 0; x < 3; x++) {
				for (int y = 0; y < 3; y++) {
					for (int z = 0; z < 3; z++) {
						((ServerPlayer) player).connection.send(new ClientboundBlockUpdatePacket(level, cornerPos.offset(x, y, z)));
					}
				}
			}
		});

		System.out.println("[Forbric] fabric-events-interaction-v0 native: InteractionEventsRouter"
				+ " registered AttackBlockCallback (BlockAttackInteractionAware) and"
				+ " PlayerBlockBreakEvents.CANCELED (3x3 client resync)");
	}
}
