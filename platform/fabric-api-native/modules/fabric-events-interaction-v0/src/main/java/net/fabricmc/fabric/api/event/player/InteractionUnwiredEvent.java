package net.fabricmc.fabric.api.event.player;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;

/**
 * An {@link Event} this module cannot fire, because the host has no equivalent firing point.
 *
 * <h2>Why this exists instead of an ordinary event</h2>
 * Handing out a normal {@code Event} that nothing ever invokes is the worst outcome available: a
 * mod registers a listener, the registration succeeds, the game runs, and the listener is never
 * called. Nothing is logged and nothing fails. That is the exact silent failure this project
 * exists to prevent — and it is strictly worse than a hard failure, because it is invisible.
 *
 * <p>So registration <b>throws</b>, naming the event and the concrete host absence. A mod that
 * uses only implemented modules is unaffected; a mod that touches one of these learns immediately
 * and precisely.
 *
 * <h2>Why it lives in the API package and not in {@code impl}</h2>
 * Because {@code PlayerBlockBreakEvents.AFTER} and both {@code PlayerPickItemEvents} constants are
 * typed {@code Event<...>} in upstream's published surface, and a subclass is the only way to keep
 * that type while making {@link #register} refuse. The class is public for the same reason
 * {@code UnwiredEvent} in {@code fabric-lifecycle-events-v1} is public: it is the documented
 * outcome a mod author will see, not an internal detail.
 *
 * @param <T> the listener type of the event that could not be wired
 */
public final class InteractionUnwiredEvent<T> extends Event<T> {

	private final String eventName;
	private final String reason;

	private InteractionUnwiredEvent(String eventName, String reason) {
		this.eventName = eventName;
		this.reason = reason;
	}

	/**
	 * Create the refusing event.
	 *
	 * @param eventName the fully qualified constant name, e.g.
	 *                  {@code PlayerBlockBreakEvents.AFTER}
	 * @param reason what the host is missing, stated concretely
	 * @param <T> the listener type
	 * @return an event whose every registration path throws
	 */
	public static <T> Event<T> create(String eventName, String reason) {
		return new InteractionUnwiredEvent<>(eventName, reason);
	}

	/** The fully qualified name of the constant that could not be wired. */
	public String eventName() {
		return eventName;
	}

	/** The concrete reason the host cannot fire it. */
	public String reason() {
		return reason;
	}

	@Override
	public void register(T listener) {
		throw new UnsupportedOperationException(
				"[Forbric] Fabric event " + eventName + " is NOT implemented on NeoForge: " + reason
						+ ". Refusing to accept a listener that would never be called.");
	}

	@Override
	public void register(Identifier phase, T listener) {
		register(listener);
	}

	@Override
	public void addPhaseOrdering(Identifier firstPhase, Identifier secondPhase) {
		throw new UnsupportedOperationException(
				"[Forbric] Fabric event " + eventName + " is NOT implemented on NeoForge: " + reason
						+ ". Phase ordering is undefined because no phase is ever dispatched.");
	}

	@Override
	public String toString() {
		return "InteractionUnwiredEvent[" + eventName + "]";
	}
}
