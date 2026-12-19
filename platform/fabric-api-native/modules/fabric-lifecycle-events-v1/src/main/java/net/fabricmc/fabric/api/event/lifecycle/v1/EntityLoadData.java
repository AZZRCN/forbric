package net.fabricmc.fabric.api.event.lifecycle.v1;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;

/**
 * Represents extra load data for an {@link Entity}.
 *
 * <h2>This interface exists so that mods link; its methods cannot be implemented</h2>
 * Upstream implements this by mixin: {@code EntityMixin} adds two fields to
 * {@link net.minecraft.world.entity.Entity} and makes {@code Entity} implement
 * {@code EntityLoadData}, and the module's access widener declares
 * {@code transitive-inject-interface net/minecraft/world/entity/Entity net/fabricmc/fabric/api/event/lifecycle/v1/EntityLoadData}
 * so that mods may cast an {@code Entity} to it.
 *
 * <p>Forbric does not patch Minecraft, so {@code Entity} cannot be made to implement this
 * interface. The two default methods therefore <b>throw</b>, as they do upstream when the mixin
 * has not been applied. That is the honest outcome and it is deterministic; the alternative —
 * returning a fabricated {@link EntitySpawnReason} or a fabricated {@code false} — would hand a
 * mod a value that is indistinguishable from a real answer.
 *
 * <p>What this means concretely for a mod:
 * <ul>
 *   <li>{@code entity instanceof EntityLoadData} is <b>false</b>, where upstream it is true.
 *       A mod that guards with {@code instanceof} takes its "not available" branch, which is a
 *       legitimate outcome and not a lie.</li>
 *   <li>A mod that casts unconditionally gets a {@link ClassCastException} at the cast, naming
 *       both types. Loud, early, and diagnosable.</li>
 *   <li>A mod that holds an {@code EntityLoadData} reference obtained some other way and calls
 *       either method gets the {@link UnsupportedOperationException} thrown below.</li>
 * </ul>
 *
 * <p>{@link ServerEntityEvents#ALLOW_LOAD} carries {@code spawnReason} and
 * {@code isLoadedFromDisk} as <b>parameters</b>, which is where those facts actually come from
 * on NeoForge ({@code EntityJoinLevelEvent.loadedFromDisk()} for the second; there is no host
 * equivalent for the first, so it is {@code null}). A mod that needs the information should use
 * that event's parameters rather than querying the entity.
 */
public interface EntityLoadData {
	/**
	 * @return The {@link EntitySpawnReason}, which can be null. On the client, this is almost
	 *         always {@link EntitySpawnReason#LOAD}.
	 * @throws UnsupportedOperationException always: Forbric cannot inject this state into
	 *                                       {@code Entity}
	 */
	default EntitySpawnReason spawnReason() {
		throw new UnsupportedOperationException(
				"[Forbric] EntityLoadData.spawnReason() is not available: it is a Fabric mixin that adds a"
						+ " field to net.minecraft.world.entity.Entity, and Forbric does not patch Minecraft."
						+ " Use ServerEntityEvents.ALLOW_LOAD's parameters instead.");
	}

	/**
	 * @return true if the entity was loaded from disk. On the client, this is always false.
	 * @throws UnsupportedOperationException always: Forbric cannot inject this state into
	 *                                       {@code Entity}
	 */
	default boolean isLoadedFromDisk() {
		throw new UnsupportedOperationException(
				"[Forbric] EntityLoadData.isLoadedFromDisk() is not available: it is a Fabric mixin that adds a"
						+ " field to net.minecraft.world.entity.Entity, and Forbric does not patch Minecraft."
						+ " Use ServerEntityEvents.ALLOW_LOAD's isLoadedFromDisk parameter instead.");
	}
}
