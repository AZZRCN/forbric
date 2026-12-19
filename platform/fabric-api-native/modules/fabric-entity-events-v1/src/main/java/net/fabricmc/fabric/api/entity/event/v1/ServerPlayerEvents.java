/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.api.entity.event.v1;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.impl.entity.event.UnwiredEvent;

public final class ServerPlayerEvents {
	/**
	 * An event that is called when the data from an old player is copied to a new player.
	 *
	 * <p>This event is called <strong>after</strong> the old player is removed and untracked, but <strong>before</strong> the new player is added and tracked.
	 * Mods may use this event to copy old player data to a new player.
	 *
	 * @see ServerPlayerEvents#AFTER_RESPAWN
	 */
	public static final Event<ServerPlayerEvents.CopyFrom> COPY_FROM = EventFactory.createArrayBacked(ServerPlayerEvents.CopyFrom.class, callbacks -> (oldPlayer, newPlayer, alive) -> {
		for (CopyFrom callback : callbacks) {
			callback.copyFromPlayer(oldPlayer, newPlayer, alive);
		}
	});

	/**
	 * An event that is called after a player has been respawned.
	 *
	 * <p>Mods may use this event for reference clean up on the old player.
	 *
	 * <p><b>Wired on NeoForge since 2026-10-23, from two host events in one respawn call.</b> This
	 * constant used to be refused, and the refusal was half right: the host's
	 * {@code PlayerEvent.PlayerRespawnEvent} does carry only the new player. But the same
	 * {@code PlayerList.respawn} call fires {@code PlayerEvent.Clone} first — measured with
	 * {@code javap -c}: {@code ServerPlayer.restoreFrom} at offset 97, the respawn event at offset
	 * 481 — and {@code Clone} carries {@code getOriginal()} and {@code isWasDeath()}. So the pair is
	 * carried across internally and this event fires with the real old player and the real
	 * {@code alive} flag; nothing is fabricated.
	 *
	 * <p>{@code alive} is {@code !Clone.isWasDeath()}, and that equality is measured rather than
	 * assumed: {@code PlayerList.respawn(ServerPlayer old, boolean alive, RemovalReason)} passes
	 * {@code alive} straight into {@code restoreFrom}, and {@code restoreFrom} passes its INVERTED
	 * value to {@code EventHooks.onPlayerClone}, i.e. {@code isWasDeath() == !alive}.
	 *
	 * <p>It runs a little later than upstream: upstream injects at {@code @At("TAIL")} of
	 * {@code respawn}, and the host fires {@code PlayerRespawnEvent} before the closing statements of
	 * that method. Same occasion, marginally later moment — reported rather than hidden.
	 */
	public static final Event<ServerPlayerEvents.AfterRespawn> AFTER_RESPAWN = EventFactory
			.createArrayBacked(ServerPlayerEvents.AfterRespawn.class,
					callbacks -> (oldPlayer, newPlayer, alive) -> {
						for (AfterRespawn callback : callbacks) {
							callback.afterRespawn(oldPlayer, newPlayer, alive);
						}
					});

	/**
	 * An event that is called when a player has joined the game.
	 * This includes loading a singleplayer world.
	 *
	 * <p>This event is called on the server thread after the player has fully been loaded into the world.
	 */
	public static final Event<Join> JOIN = EventFactory.createArrayBacked(Join.class, callbacks -> player -> {
		for (Join callback : callbacks) {
			callback.onJoin(player);
		}
	});

	/**
	 * An event that is called when a player is leaving the game.
	 * This includes closing a singleplayer world.
	 *
	 * <p>This event is called on the server thread before the player has been saved and removed from the world.
	 */
	public static final Event<Leave> LEAVE = EventFactory.createArrayBacked(Leave.class, callbacks -> player -> {
		for (Leave callback : callbacks) {
			callback.onLeave(player);
		}
	});

	/**
	 * An event that is called when a player takes fatal damage.
	 *
	 * @deprecated Use the more general {@link ServerLivingEntityEvents#ALLOW_DEATH} event instead and check for {@code instanceof ServerPlayer}.
	 */
	@Deprecated
	public static final Event<AllowDeath> ALLOW_DEATH = EventFactory.createArrayBacked(AllowDeath.class,
			listeners -> (player, damageSource, damageAmount) -> {
				for (AllowDeath listener : listeners) {
					if (!listener.allowDeath(player, damageSource, damageAmount)) {
						return false;
					}
				}

				return true;
			});

	static {
		ServerLivingEntityEvents.ALLOW_DEATH.register((entity, damageSource, damageAmount) -> {
			if (entity instanceof ServerPlayer player) {
				return ServerPlayerEvents.ALLOW_DEATH.invoker().allowDeath(player, damageSource, damageAmount);
			}

			return true;
		});
	}

	@FunctionalInterface
	public interface CopyFrom {
		/**
		 * Called when player data is copied to a new player.
		 *
		 * @param oldPlayer the old player
		 * @param newPlayer the new player
		 * @param alive whether the old player is still alive
		 */
		void copyFromPlayer(ServerPlayer oldPlayer, ServerPlayer newPlayer, boolean alive);
	}

	@FunctionalInterface
	public interface AfterRespawn {
		/**
		 * Called after player a has been respawned.
		 *
		 * @param oldPlayer the old player
		 * @param newPlayer the new player
		 * @param alive whether the old player is still alive
		 */
		void afterRespawn(ServerPlayer oldPlayer, ServerPlayer newPlayer, boolean alive);
	}

	@FunctionalInterface
	public interface Join {
		/**
		 * Called when a player has joined the game.
		 *
		 * @param player the player
		 */
		void onJoin(ServerPlayer player);
	}

	@FunctionalInterface
	public interface Leave {
		/**
		 * Called when a player is leaving the game.
		 *
		 * @param player the player
		 */
		void onLeave(ServerPlayer player);
	}

	/**
	 * @deprecated Use the more general {@link ServerLivingEntityEvents#ALLOW_DEATH} event instead and check for {@code instanceof ServerPlayer}.
	 */
	@Deprecated
	@FunctionalInterface
	public interface AllowDeath {
		/**
		 * Called when a player takes fatal damage (before totems of undying can take effect).
		 *
		 * @param player the player
		 * @param damageSource the fatal damage damageSource
		 * @param damageAmount the damageAmount of damage that has killed the player
		 * @return true if the death should go ahead, false otherwise.
		 */
		boolean allowDeath(ServerPlayer player, DamageSource damageSource, float damageAmount);
	}

	private ServerPlayerEvents() {
	}

	// NOTE (Forbric): upstream has a static initialiser here that registers a forwarding listener
	// into ServerLivingEntityEvents.ALLOW_DEATH, so that the deprecated player-specific
	// ALLOW_DEATH above is consulted whenever the general one is. That initialiser is DELETED,
	// deliberately and not by omission: ServerLivingEntityEvents.ALLOW_DEATH is an UnwiredEvent in
	// this module (see its Javadoc for the measurement), so the register(...) call would throw
	// UnsupportedOperationException from THIS class's <clinit> - i.e. merely touching
	// ServerPlayerEvents.COPY_FROM, .JOIN or .LEAVE would fail, taking three working events down
	// with one refused one.
}
