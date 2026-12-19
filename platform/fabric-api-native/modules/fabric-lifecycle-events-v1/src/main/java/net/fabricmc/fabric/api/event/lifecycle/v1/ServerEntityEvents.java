package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Entity lifecycle events on the server.
 *
 * <h2>Wiring</h2>
 * <table border="1">
 *   <caption>Fabric event to NeoForge firing point</caption>
 *   <tr><th>Fabric</th><th>NeoForge</th><th>posted at</th><th>exact?</th></tr>
 *   <tr><td>{@link #ENTITY_LOAD}</td><td>{@code EntityJoinLevelEvent}</td>
 *       <td>{@code PersistentEntitySectionManager.addEntity} (patched line 75);
 *       also {@code ServerLevel.addPlayer:1013}</td><td><b>no</b> - see below</td></tr>
 *   <tr><td>{@link #ALLOW_LOAD}</td><td>{@code EntityJoinLevelEvent} cancellation</td>
 *       <td>same</td><td><b>nearly</b> - see below</td></tr>
 *   <tr><td>{@link #ENTITY_UNLOAD}</td><td>{@code EntityLeaveLevelEvent}</td>
 *       <td>{@code ServerLevel$EntityCallbacks.onTrackingEnd} (patched line 2004)</td>
 *       <td><b>no</b> - see below</td></tr>
 *   <tr><td>{@link #EQUIPMENT_CHANGE}</td><td>{@code LivingEquipmentChangeEvent}</td>
 *       <td>{@code LivingEntity.collectEquipmentChanges} (patched line 3061)</td>
 *       <td><b>yes</b></td></tr>
 * </table>
 *
 * <h2>{@link #ENTITY_LOAD} is approximated, and the approximation is visible</h2>
 * Upstream fires at {@code @At("TAIL")} of {@code ServerLevel$EntityCallbacks.onTrackingStart} —
 * that is, when the entity <b>starts being tracked</b> by the level, which happens only when its
 * chunk reaches an accessible visibility. NeoForge posts {@code EntityJoinLevelEvent} from
 * {@code PersistentEntitySectionManager.addEntity}, which is <b>earlier</b>: the entity is not yet
 * in the entity section and is not yet tracked. It also fires for entities that are never
 * tracked (an always-ticking entity, a player the level force-adds), where upstream's
 * {@code onTrackingStart} may not.
 *
 * <p>What that costs a listener: inside {@code ENTITY_LOAD} on Forbric,
 * {@code level.getEntity(uuid)} and {@code level.getEntities()} do <b>not</b> yet contain the
 * entity, whereas upstream they do. Reported once at runtime.
 *
 * <p>Why it is wired anyway: "this entity has entered this server level" is the same fact, and
 * the alternatives are worse — there is no tracking-start event on NeoForge at all, so the only
 * other option is to leave a very widely used event unwired and break working mods. The
 * divergence is a stricter timing, not a different event.
 *
 * <h2>{@link #ALLOW_LOAD} is cancellation, and cancellation has an extra effect</h2>
 * Upstream returns a boolean from a {@code @Inject(cancellable = true)} on
 * {@code PersistentEntitySectionManager.addEntity}; {@code false} makes the method return
 * {@code false} without adding the entity. NeoForge's {@code EntityJoinLevelEvent} is
 * {@code ICancellableEvent} posted at the <b>head</b> of that same method with an early
 * {@code return false} — the identical control flow. The only difference is the extra effects a
 * cancelled {@code EntityJoinLevelEvent} has elsewhere: {@code ServerLevel.addPlayer} also
 * checks it, and NeoForge's own listeners may act on the cancellation. That is a superset, not a
 * substitution, and it is reported once at runtime.
 *
 * <p>{@code spawnReason} is passed as {@code null}: NeoForge has no per-entity spawn reason at
 * this point (see {@link EntityLoadData}). Upstream can supply it because its mixin records it
 * earlier. Passing a fabricated reason would be worse than passing {@code null}, which is a value
 * upstream explicitly documents as possible.
 *
 * <h2>{@link #ENTITY_UNLOAD} fires after the entity has left, not before</h2>
 * Upstream injects at {@code @At("HEAD")} of {@code onTrackingEnd}, so the entity is still in the
 * level's player/entity state. NeoForge posts {@code EntityLeaveLevelEvent} as the <b>last</b>
 * statement of {@code onTrackingEnd}, after {@code entity.onRemovedFromLevel()}. A listener that
 * touches level state on unload sees it already removed on Forbric. Reported once at runtime.
 *
 * <h2>{@link #EQUIPMENT_CHANGE} is exact, and was the one that needed the most care</h2>
 * Upstream injects at the {@code INVOKE} of {@code Map.put} inside
 * {@code LivingEntity.collectEquipmentChanges}. NeoForge posts {@code LivingEquipmentChangeEvent}
 * at the <b>first statement of the loop body</b>, i.e. immediately after
 * {@code this.equipmentHasChanged(previous, current)} and before the {@code Map.put}. Both are
 * inside the same per-slot iteration, both carry the same {@code previous}/{@code current} pair
 * for the same slot, both fire once per changed slot. The only difference is that upstream's
 * {@code changedItems} map already has the entry while NeoForge's does not — a local variable no
 * listener can reach.
 */
public final class ServerEntityEvents {
	private ServerEntityEvents() {
	}

	/**
	 * Called when an Entity is loaded into a ServerLevel.
	 *
	 * <p>When this event is called, the entity is already in the level.
	 *
	 * <p>See the class Javadoc: on Forbric the entity is not yet in the level's entity section.
	 * The {@code spawnReason} is always {@code null}.
	 *
	 * @see Entity#spawnReason()
	 * @see Entity#isLoadedFromDisk()
	 */
	public static final Event<ServerEntityEvents.Load> ENTITY_LOAD = EventFactory.createArrayBacked(ServerEntityEvents.Load.class, callbacks -> (entity, level) -> {
		for (Load callback : callbacks) {
			callback.onLoad(entity, level);
		}
	});

	/**
	 * Called right before an {@link Entity} is loaded into a {@link ServerLevel}. Mods can cancel
	 * this to prevent the entity from loading in.
	 *
	 * <p>Wired to the cancellation of {@code EntityJoinLevelEvent}.
	 */
	public static final Event<AllowLoad> ALLOW_LOAD = EventFactory.createArrayBacked(AllowLoad.class, callbacks -> (entity, level, spawnReason, isLoadedFromDisk) -> {
		for (AllowLoad callback : callbacks) {
			if (!callback.onAllowLoad(entity, level, spawnReason, isLoadedFromDisk)) {
				return false;
			}
		}

		return true;
	});

	/**
	 * Called when an Entity is unloaded from a ServerLevel.
	 *
	 * <p>This event is called before the entity is removed from the level.
	 *
	 * <p>See the class Javadoc: on Forbric the entity has already had
	 * {@code onRemovedFromLevel()} called.
	 */
	public static final Event<ServerEntityEvents.Unload> ENTITY_UNLOAD = EventFactory.createArrayBacked(ServerEntityEvents.Unload.class, callbacks -> (entity, level) -> {
		for (Unload callback : callbacks) {
			callback.onUnload(entity, level);
		}
	});

	/**
	 * Called during {@link LivingEntity#tick()} if the Entity's equipment has been changed or
	 * mutated.
	 *
	 * <p>This event is also called when the entity joins the level. A change in equipment is
	 * determined by {@link ItemStack#matches(ItemStack, ItemStack)}.
	 */
	public static final Event<EquipmentChange> EQUIPMENT_CHANGE = EventFactory.createArrayBacked(EquipmentChange.class, callbacks -> (livingEntity, equipmentSlot, previous, next) -> {
		for (EquipmentChange callback : callbacks) {
			callback.onChange(livingEntity, equipmentSlot, previous, next);
		}
	});

	@FunctionalInterface
	public interface Load {
		void onLoad(Entity entity, ServerLevel level);
	}

	@FunctionalInterface
	public interface AllowLoad {
		/**
		 * Called right before an {@link Entity} is loaded into a {@link ServerLevel}.
		 *
		 * @param spawnReason always {@code null} on Forbric; see {@link EntityLoadData}
		 * @return true to allow the load, false to cancel the load.
		 */
		boolean onAllowLoad(Entity entity, ServerLevel level, EntitySpawnReason spawnReason, boolean isLoadedFromDisk);
	}

	@FunctionalInterface
	public interface Unload {
		void onUnload(Entity entity, ServerLevel level);
	}

	@FunctionalInterface
	public interface EquipmentChange {
		void onChange(LivingEntity livingEntity, EquipmentSlot equipmentSlot, ItemStack previousStack, ItemStack currentStack);
	}
}
