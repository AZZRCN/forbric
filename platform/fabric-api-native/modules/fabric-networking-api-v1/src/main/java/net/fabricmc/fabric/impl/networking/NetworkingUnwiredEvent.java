package net.fabricmc.fabric.impl.networking;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;

/**
 * An {@link Event} this module cannot fire, because the host has no equivalent firing point.
 *
 * <p>Same mechanism, and the same reasoning, as {@code InteractionUnwiredEvent} in
 * {@code fabric-events-interaction-v0} and {@code UnwiredEvent} in
 * {@code fabric-lifecycle-events-v1}: handing out a normal {@code Event} that nothing ever invokes
 * is the worst outcome available, because the mod registers successfully, the game runs, and the
 * listener is never called with no error and no warning. Registration therefore <b>throws</b>,
 * naming the event and the concrete host absence.
 *
 * <p>It lives in {@code impl} rather than in the API packages because — unlike
 * {@code InteractionUnwiredEvent} — no class name here has to keep a specific home: the constants
 * it backs are all declared by classes that live in the API packages, and only the constant's
 * runtime type comes from here.
 *
 * <p><b>Nothing in this module is backed by this class as of 2026-10-26.</b> The last refused event
 * constant - {@code ClientConfigurationConnectionEvents.DISCONNECT} - became a real event with a
 * measured drive, so the networking module now publishes no event it cannot fire, and its ledger
 * prints {@code unwired=0}. The class is kept rather than deleted because it is the mechanism a
 * future refusal must use: a future event that cannot be fired must be constructed here, which throws
 * on registration and names the host absence, instead of being handed out as a normal event that
 * nothing calls.
 *
 * @param <T> the listener type of the event that could not be wired
 */
public final class NetworkingUnwiredEvent<T> extends Event<T> {

	private final String eventName;
	private final String reason;

	private NetworkingUnwiredEvent(Class<T> listenerType, String eventName, String reason) {
		this.eventName = eventName;
		this.reason = reason;
		// Same defect, same repair as UnwiredEvent: a non-null stand-in rather than a null invoker.
		this.invoker = net.fabricmc.fabric.impl.base.event.RefusingInvoker.create(listenerType, eventName,
				reason);
	}

	/**
	 * Create the refusing event.
	 *
	 * @param eventName the fully qualified constant name, e.g. {@code ServerLoginConnectionEvents.INIT}
	 * @param reason    what the host is missing, stated concretely
	 * @param <T>       the listener type
	 * @return an event whose every registration path throws
	 */
	public static <T> Event<T> create(Class<T> listenerType, String eventName, String reason) {
		return new NetworkingUnwiredEvent<>(listenerType, eventName, reason);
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
		return "NetworkingUnwiredEvent[" + eventName + "]";
	}
}
