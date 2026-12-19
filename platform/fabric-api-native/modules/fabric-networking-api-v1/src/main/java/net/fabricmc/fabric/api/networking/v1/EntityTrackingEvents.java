package net.fabricmc.fabric.api.networking.v1;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events for when an entity starts or stops being tracked by a player's client.
 *
 * <p>Wired to NeoForge's own {@code PlayerEvent.StartTracking} / {@code PlayerEvent.StopTracking}.
 * The moments were compared against upstream's mixin points in the deployed patched sources; the
 * arguments are handed over unchanged (upstream's {@code (Entity, ServerPlayer)} is the same pair
 * NeoForge's events carry, in the same order).
 *
 * <p>One divergence is reported at runtime the first time either fires; see
 * {@code fabric.mod.json} → {@code divergences-reported-at-runtime}.
 */
public final class EntityTrackingEvents {

	/**
	 * Invoked before an entity begins being tracked by a player's client.
	 */
	public static final Event<StartTracking> START_TRACKING = EventFactory.createArrayBacked(
			StartTracking.class,
			callbacks -> (entity, player) -> {
				for (StartTracking callback : callbacks) {
					callback.onStartTracking(entity, player);
				}
			});

	/**
	 * Invoked after a player's client stops tracking an entity.
	 */
	public static final Event<StopTracking> STOP_TRACKING = EventFactory.createArrayBacked(
			StopTracking.class,
			callbacks -> (entity, player) -> {
				for (StopTracking callback : callbacks) {
					callback.onStopTracking(entity, player);
				}
			});

	private EntityTrackingEvents() {
	}

	@FunctionalInterface
	public interface StartTracking {
		void onStartTracking(Entity entity, ServerPlayer player);
	}

	@FunctionalInterface
	public interface StopTracking {
		void onStopTracking(Entity entity, ServerPlayer player);
	}
}
