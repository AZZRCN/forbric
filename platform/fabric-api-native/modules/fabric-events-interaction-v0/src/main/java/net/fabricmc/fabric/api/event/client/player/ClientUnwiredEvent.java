package net.fabricmc.fabric.api.event.client.player;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;

/**
 * An {@link Event} on the <b>client</b> side that this module cannot fire, because the host has no
 * equivalent firing point.
 *
 * <p>Same contract as {@code net.fabricmc.fabric.api.event.player.InteractionUnwiredEvent}, and
 * kept as a separate class for the same reason the previous module keeps
 * {@code ClientUnwiredEvent} separate: the client half of a module is compiled and ledgered but
 * has not been exercised on a live client by this project's acceptance harness, which runs a
 * dedicated server. A reader of the source should be able to tell the two halves apart without
 * reasoning about which package a class happens to live in.
 *
 * <p>Registration <b>throws</b>, naming the event and the concrete host absence, rather than
 * handing back an event nothing will ever invoke.
 *
 * @param <T> the listener type of the event that could not be wired
 */
public final class ClientUnwiredEvent<T> extends Event<T> {

	private final String eventName;
	private final String reason;

	private ClientUnwiredEvent(String eventName, String reason) {
		this.eventName = eventName;
		this.reason = reason;
	}

	/**
	 * Create the refusing event.
	 *
	 * @param eventName the fully qualified constant name
	 * @param reason what the host is missing, stated concretely
	 * @param <T> the listener type
	 * @return an event whose every registration path throws
	 */
	public static <T> Event<T> create(String eventName, String reason) {
		return new ClientUnwiredEvent<>(eventName, reason);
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
		return "ClientUnwiredEvent[" + eventName + "]";
	}
}
