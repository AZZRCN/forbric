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

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.LivingEntity;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Events related to elytra flight for living entities. Elytra flight is also known as "fall flying".
 */
public final class EntityElytraEvents {
	/**
	 * An event to check if elytra flight (both through normal and custom elytras) is allowed.
	 * All listeners need to return true to allow the entity to fly, otherwise elytra flight will be blocked/stopped.
	 *
	 * <h2>Forbric: where this fires, and why the anchor is NOT upstream's</h2>
	 * <p>Two method hooks in {@code LivingEntityMixin}, at the same two host methods upstream uses:
	 *
	 * <ol>
	 *   <li><b>HEAD of {@code LivingEntity.canGlide(boolean)}</b>, cancellable. Upstream injects at the
	 *       {@code GETSTATIC EquipmentSlot.VALUES} inside {@code canGlide}, and that anchor is absent
	 *       here for a reason worth stating: on this host {@code canGlide(boolean)} short-circuits on
	 *       the {@code GLIDING_FLIGHT} attribute (offsets 32-47, measured with {@code javap -p -c -l}
	 *       on 2026-10-25) and only reaches the {@code EquipmentSlot.VALUES} loop at offset 48 when that
	 *       attribute is zero. NeoForge turns the elytra's {@code GLIDER} component into a
	 *       {@code +1 gliding_flight} modifier, so an elytra-wearing entity takes the short-circuit and
	 *       an anchor at the item loop would NEVER be reached for exactly the case the event exists for.
	 *       The HEAD of the overload is before the attribute read, so a veto there really vetoes. The
	 *       one-argument {@code canGlide()} is a two-line delegate to it, so hooking the overload covers
	 *       it as well.</li>
	 *   <li><b>The {@code Util.getRandom} INVOKE inside {@code updateFallFlying}</b> (offset 93,
	 *       {@code allow = 1}), cancellable - upstream's second anchor, unchanged. It is reached only
	 *       when the fall-flying entity is airborne AND vanilla's own {@code canGlide()} check passed a
	 *       few instructions earlier, so a false answer here clears the flag with the host's own
	 *       {@code stopFallFlying()} and cancels the rest of the tick. A deterministic listener can only
	 *       reach this second anchor by allowing the {@code canGlide} consult of the same tick and
	 *       vetoing the recheck, which is a legitimate shape (a per-call budget: "allow the check,
	 *       refuse the tick").</li>
	 * </ol>
	 *
	 * <p>Returning {@code false} from any listener vetoes, and the veto has an immediate effect&#58; on
	 * the {@code canGlide} path vanilla itself clears the flag when the answer is false, and on the
	 * per-tick path this module clears it. With no listeners the invoker returns {@code true} and
	 * nothing changes.
	 */
	public static final Event<Allow> ALLOW = EventFactory.createArrayBacked(Allow.class, callbacks -> entity -> {
		for (Allow callback : callbacks) {
			if (!callback.allowElytraFlight(entity)) {
				return false;
			}
		}

		return true;
	});

	/**
	 * An event to grant elytra flight to living entities when some condition is met.
	 * Will be called when players try to start elytra flight by pressing space in mid-air, and every tick for all flying living entities to check if elytra flight is still allowed.
	 *
	 * <p>Items that wish to enable custom elytra flight when worn in the chest equipment slot can add the {@link DataComponents#GLIDER} component to an item.
	 *
	 * <h2>Forbric: both call shapes are real, and {@code tickElytra} is the whole point</h2>
	 * <p>From the same two method hooks as {@link #ALLOW}, and this is what the flag means:
	 *
	 * <ul>
	 *   <li><b>{@code tickElytra = false}</b> at the HEAD of {@code LivingEntity.canGlide(boolean)} -
	 *       "may this entity glide at all". Returning {@code true} here is a real grant: a living entity
	 *       with no elytra and no {@code GLIDING_FLIGHT} attribute can then fly, because vanilla's own
	 *       answer is replaced. This is also the path {@code Player.tryToStartFallFlying()} takes, i.e.
	 *       the one a player pressing jump in mid-air hits.</li>
	 *   <li><b>{@code tickElytra = true}</b> at the {@code Util.getRandom} INVOKE inside
	 *       {@code updateFallFlying} - the per-tick recheck, and the anchor itself sits inside vanilla's
	 *       every-20th-tick glider-damage branch, so in practice it is consulted there. Returning
	 *       {@code true} cancels the rest of that tick's glider handling, which is how a custom elytra
	 *       gets to consume its own resources instead.</li>
	 * </ul>
	 *
	 * <p>The two shapes are not interchangeable: a listener that treats them as one cannot tell "may
	 * this entity fly" from "this entity is flying, do the per-tick work", and an implementation that
	 * hardcoded either value would pass a single-shape test and fail a drive that asserts the observed
	 * flag differs between the paths.
	 *
	 * <p>Order with {@link #ALLOW}, which is the answer to "does the veto hold when the grant says
	 * yes": on the {@code canGlide} path the veto RETURNS EARLY, so the grant is never consulted for a
	 * vetoed entity. On the per-tick path the two are consulted in sequence with no early return (that
	 * is upstream's handler shape), so a tick can show both being asked - but a veto there clears the
	 * flag and cancels, and the grant's {@code true} cannot undo that. The drive measures both orders.
	 */
	public static final Event<Custom> CUSTOM = EventFactory.createArrayBacked(Custom.class, callbacks -> (entity, tickElytra) -> {
		for (Custom callback : callbacks) {
			if (callback.useCustomElytra(entity, tickElytra)) {
				return true;
			}
		}

		return false;
	});

	@FunctionalInterface
	public interface Allow {
		/**
		 * @return false to block elytra flight, true to allow it (unless another listener returns false)
		 */
		boolean allowElytraFlight(LivingEntity entity);
	}

	@FunctionalInterface
	public interface Custom {
		/**
		 * Try to use a custom elytra for an entity.
		 * A custom elytra is anything that allows an entity to enter and continue elytra flight when some condition is met.
		 * Listeners should follow the following pattern:
		 * <pre>{@code
		 * EntityElytraEvents.CUSTOM.register((entity, tickElytra) -> {
		 *     if (check if condition for custom elytra is met) {
		 *         if (tickElytra) {
		 *             // Optionally consume some resources that are being used up in order to fly, for example damaging an item.
		 *             // Optionally perform other side effects of elytra flight, for example playing a sound.
		 *         }
		 *         // Allow entering/continuing elytra flight with this custom elytra
		 *         return true;
		 *     }
		 *     // Condition for the custom elytra is not met: don't let players enter or continue elytra flight (unless another elytra is available).
		 *     return false;
		 * });
		 * }</pre>
		 *
		 * @param entity     the entity
		 * @param tickElytra false if this is just to check if the custom elytra can be used, true if the custom elytra should also be ticked, i.e. perform side-effects of flying such as using resources.
		 * @return true to use a custom elytra, enabling elytra flight for the entity and cancelling subsequent handlers
		 */
		boolean useCustomElytra(LivingEntity entity, boolean tickElytra);
	}

	private EntityElytraEvents() {
	}
}
