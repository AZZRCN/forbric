package net.fabricmc.fabric.api.event.client.player;

import net.minecraft.world.entity.player.Inventory;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;

/**
 * Client-side events for scrolling the hotbar.
 *
 * <h2>Where this module fires them, and the honest account of the divergence</h2>
 * NeoForge's {@code InputEvent.MouseScrollingEvent}, posted from {@code ClientHooks.onMouseScroll}
 * inside {@code MouseHandler.onScroll}. Upstream's {@code MouseHandlerMixin} wraps the
 * {@code Inventory.setSelectedSlot(int)} call a few statements further down.
 *
 * <p>This is <b>not</b> the same moment and the module does not pretend it is. Three differences
 * are reported at runtime the first time {@link #ALLOW} fires:
 *
 * <ol>
 *   <li><b>The slot numbers are computed here, not read from the host.</b> Upstream's wrap point
 *       is inside the host's own slot arithmetic, so it receives the host's {@code currentSlot}
 *       and its already-decided {@code newSlot}. NeoForge's event fires before that arithmetic.
 *       The module therefore re-derives the pair: {@code currentSlot} from the player's inventory,
 *       and {@code newSlot} by the same rule the host is about to apply (advance by the sign of
 *       the scroll, wrap within the nine hotbar slots), including the "no movement" case the host
 *       produces when nothing is held down.</li>
 *   <li><b>{@code ALLOW} cancelling is a superset of upstream returning false.</b> Upstream
 *       returning {@code false} simply skips the {@code setSelectedSlot} call, and the host then
 *       carries on with the rest of the scroll handler. Cancelling NeoForge's event stops the
 *       whole mouse-scroll input event. A spectator or a player with a container open may see the
 *       difference.</li>
 *   <li><b>The offsets are the host's scaled offsets.</b> Both platforms apply
 *       {@code scrollSensitivity} before the event, so the {@code xOffset}/{@code yOffset}
 *       arguments carry the same units upstream's mixin documents.</li>
 * </ol>
 *
 * <p>It is wired rather than refused because the listener's decision — allow or deny a hotbar
 * scroll — is expressible and at the right trigger, and because the difference is bounded and
 * observable. A refusal would tell a mod author less than this note does.
 */
public final class ClientHotbarScrollEvents {
	/**
	 * Called before the hotbar selection changes. Returning {@code false} from any listener
	 * prevents the change.
	 */
	public static final Event<Allow> ALLOW = EventFactory.createArrayBacked(Allow.class, listeners -> (inventory, currentSlot, newSlot, xOffset, yOffset) -> {
		for (Allow listener : listeners) {
			boolean allow = listener.allowScroll(inventory, currentSlot, newSlot, xOffset, yOffset);

			if (!allow) {
				return false;
			}
		}

		return true;
	});

	/** Called immediately before the hotbar selection changes. */
	public static final Event<Before> BEFORE = EventFactory.createArrayBacked(Before.class, listeners -> (inventory, currentSlot, newSlot, xOffset, yOffset) -> {
		for (Before listener : listeners) {
			listener.beforeScroll(inventory, currentSlot, newSlot, xOffset, yOffset);
		}
	});

	/** Called immediately after the hotbar selection changes. */
	public static final Event<After> AFTER = EventFactory.createArrayBacked(After.class, listeners -> (inventory, currentSlot, newSlot, xOffset, yOffset) -> {
		for (After listener : listeners) {
			listener.afterScroll(inventory, currentSlot, newSlot, xOffset, yOffset);
		}
	});

	@FunctionalInterface
	public interface Allow {
		boolean allowScroll(Inventory inventory, int currentSlot, int newSlot, double xOffset, double yOffset);
	}

	@FunctionalInterface
	public interface Before {
		void beforeScroll(Inventory inventory, int currentSlot, int newSlot, double xOffset, double yOffset);
	}

	@FunctionalInterface
	public interface After {
		void afterScroll(Inventory inventory, int currentSlot, int newSlot, double xOffset, double yOffset);
	}

	private ClientHotbarScrollEvents() {
	}
}
