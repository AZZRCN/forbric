package net.fabricmc.fabric.api.client.event.lifecycle.v1;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;

/**
 * The client half of {@code UnwiredEvent}'s job.
 *
 * <p>Separate from {@link UnwiredEvent} only so that the client package does not have to import
 * the server package: on a dedicated server the client event classes are never touched, and
 * keeping their dependencies inside {@code net.fabricmc.fabric.api.client...} keeps it that way.
 * The behaviour is identical.
 *
 * @param <T> the listener type of the event that could not be wired
 */
public final class ClientUnwiredEvent<T> extends Event<T> {

	private final String eventName;
	private final String reason;

	public ClientUnwiredEvent(String eventName, String reason) {
		this.eventName = eventName;
		this.reason = reason;
	}

	public String eventName() {
		return eventName;
	}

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
