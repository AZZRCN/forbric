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
 * Callback for right-clicking ("using") an entity.
 *
 * <h2>Where this module fires it</h2>
 * NeoForge's {@code PlayerInteractEvent.EntityInteract}, posted from
 * {@code CommonHooks.onInteractEntity} at the head of {@code Player.interactOn(Entity,
 * InteractionHand, Vec3)}. Upstream injects at the {@code getItemInHand} call inside
 * {@code ServerGamePacketListenerImpl.handleInteract} on the server and at the
 * {@code MultiPlayerGameMode.interact} call inside {@code Minecraft.startUseItem} on the client —
 * both of which are on the path that reaches {@code interactOn}, so the position is equivalent.
 *
 * <h2>Why the {@link EntityHitResult} is not null here, and how it is built</h2>
 * Upstream constructs one from the packet's own hit vector, and the packet is not reachable from a
 * NeoForge event. The module therefore rebuilds the identical expression from what the event does
 * carry:
 *
 * <pre>{@code target + event.getLocation()}</pre>
 *
 * <p>The addition is not decoration, and omitting it would hand listeners a wrong position. The
 * value NeoForge puts in {@code EntityInteract.getLocation()} is the <b>relative</b> vector that
 * {@code ServerboundInteractPacket} carries: the client computes
 * {@code hitResult.getLocation().subtract(entity.getX(), entity.getY(), entity.getZ())}
 * ({@code MultiPlayerGameMode.interact}, line 482 of the deployed patched source) and the server
 * passes that raw value through {@code handleInteract} to {@code Player.interactOn} without ever
 * converting it back. That is verified from the deployed artefacts, not assumed:
 * {@code CommonHooks.onInteractEntity}'s bytecode constructs {@code EntityInteract} directly from
 * its {@code Vec3} argument with no arithmetic, and NeoForge's patch to
 * {@code ServerGamePacketListenerImpl} does not touch {@code handleInteract} at all.
 *
 * <p>Upstream's mixin performs exactly this addition, from the same packet field, so the value a
 * listener receives here equals the one it receives on Fabric. It is <b>never</b> null on this
 * platform, unlike on a platform where the callback could be reached without a hit result.
 */
public interface UseEntityCallback {
	Event<UseEntityCallback> EVENT = EventFactory.createArrayBacked(UseEntityCallback.class,
			(listeners) -> (player, level, hand, entity, hitResult) -> {
				for (UseEntityCallback event : listeners) {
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
