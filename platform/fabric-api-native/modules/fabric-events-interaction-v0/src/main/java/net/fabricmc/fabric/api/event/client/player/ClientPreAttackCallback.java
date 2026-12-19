package net.fabricmc.fabric.api.event.client.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client-side callback fired before the local player attacks.
 *
 * <h2>Where this module fires it — refused, and why "close" is not available here</h2>
 * Upstream's {@code MinecraftMixin} fires this from {@code Minecraft.handleKeybinds}, at the
 * {@code LocalPlayer#isUsingItem} call, and <b>caches the answer</b>: the value is stored in a
 * mixin field and then read at the head of {@code Minecraft.startAttack} and
 * {@code Minecraft.continueAttack} to cancel each of them. The callback therefore decides whether
 * the click that is about to happen becomes an attack, and the decision survives into two other
 * methods.
 *
 * <p>NeoForge has no event at {@code handleKeybinds}, at {@code startAttack} or at
 * {@code continueAttack}. Its nearest client input facilities are
 * {@code InputEvent.InteractionKeyMappingTriggered} — which fires from the key-mapping dispatch
 * inside the same input handling, but is keyed to a mapping rather than to a click count and is
 * not the same decision point — and {@code InputEvent.MouseButton.Pre}, which is a raw button
 * event before any of the attack logic. Neither can express "the attack about to be performed,
 * with the click count the host computed, and suppress it". Mapping to either would report a
 * different trigger with different arguments, and a listener that suppressed attacks would
 * suppress the wrong ones.
 *
 * <p>So this callback is refused by name and registering a listener throws. It is the same
 * decision the previous module made for
 * {@code ClientTickEvents.START_LEVEL_TICK} / {@code END_LEVEL_TICK}: no firing point, so no
 * silent event.
 */
public interface ClientPreAttackCallback {
	/** Refused; see the interface Javadoc. */
	Event<ClientPreAttackCallback> EVENT = net.fabricmc.fabric.api.event.EventFactory.createArrayBacked(
			ClientPreAttackCallback.class,
			listeners -> (client, player, clickCount) -> {
				for (ClientPreAttackCallback listener : listeners) {
					if (!listener.onClientPlayerPreAttack(client, player, clickCount)) {
						return false;
					}
				}

				return true;
			});

	/**
	 * Called before the client player attacks.
	 *
	 * @param client the Minecraft client
	 * @param player the local player
	 * @param clickCount the number of times the attack key has been pressed
	 * @return true to cancel the attack
	 */
	boolean onClientPlayerPreAttack(Minecraft client, LocalPlayer player, int clickCount);
}
