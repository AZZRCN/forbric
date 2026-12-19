package net.fabricmc.fabric.api.event.player;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.EntityHitResult;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Callback for left-clicking ("attacking") an entity.
 *
 * <h2>Where this module fires it</h2>
 * NeoForge's {@code AttackEntityEvent}, posted from {@code Player.attack(Entity)}. On Fabric the
 * callback is injected at that same method's <b>{@code HEAD}</b>; NeoForge posts the event from
 * the first statement of the method body, which is the same position.
 *
 * <p>Two arguments cannot be supplied by the host event and are passed as upstream's own mixin
 * passes them: {@link InteractionHand#MAIN_HAND} and a {@code null} {@link EntityHitResult}. That
 * is not an approximation — upstream's {@code PlayerMixin.onPlayerInteractEntity} hard-codes
 * exactly those two values, so a listener sees the identical pair.
 *
 * <p>The divergence is in what happens <b>after</b> the listener returns: NeoForge moves
 * {@code onAttack()} — which resets the attack-strength ticker — to the end of {@code attack},
 * so a cancelled event skips it here whereas on Fabric it has already run. The module reports
 * that at runtime the first time the event fires.
 */
public interface AttackEntityCallback {
	Event<AttackEntityCallback> EVENT = EventFactory.createArrayBacked(AttackEntityCallback.class,
			(listeners) -> (player, level, hand, entity, hitResult) -> {
				for (AttackEntityCallback event : listeners) {
					InteractionResult result = event.interact(player, level, hand, entity, hitResult);

					if (result != InteractionResult.PASS) {
						return result;
					}
				}

				return InteractionResult.PASS;
			}
	);

	InteractionResult interact(Player player, Level level, InteractionHand hand, Entity entity, EntityHitResult hitResult);
}
