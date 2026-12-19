package net.fabricmc.fabric.impl.entity.event;

import net.minecraft.resources.Identifier;

import net.fabricmc.fabric.api.event.Event;

/**
 * An {@link Event} that this module cannot fire, because the deployed NeoForge host has no firing
 * point for it.
 *
 * <h2>Why this class exists instead of a working event</h2>
 * The alternative — handing out an ordinary {@code Event} that nothing ever invokes — is the single
 * most dangerous outcome available here. A mod registers a listener, the registration succeeds, the
 * game runs, and the listener is never called. Nothing is logged. The mod appears to load and
 * silently does not work. That is the failure class this project exists to prevent, and it is
 * strictly worse than a hard failure because it is invisible.
 *
 * <p>So: registration <b>throws</b>, with the event's name and the concrete reason the host cannot
 * provide it. A mod that uses only implemented events is unaffected; a mod that touches one of these
 * learns immediately and precisely which event, and why.
 *
 * <h2>Which events are in this state, and why</h2>
 * See the class Javadoc of {@code net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents},
 * {@code EntityElytraEvents}, {@code ServerLivingEntityEvents}, {@code ServerPlayerEvents} and
 * {@code ServerEntityLevelChangeEvents}. Every one of them names the specific NeoForge absence it is
 * blocked on, not a generic excuse, and every reason is a measurement against the deployed jars
 * (see {@code probe/evidence/FABRIC-ENTITY-EVENTS-V1-2026-10-07.md}).
 *
 * <p>Note the deliberate asymmetry, which is the same one {@code fabric-lifecycle-events-v1} draws:
 * an event whose firing point is <i>close but not identical</i> is <b>wired</b>, with the divergence
 * reported at runtime. Only an event with no defensible firing point at all is unwired.
 *
 * @param <T> the listener type of the event that could not be wired
 */
public final class UnwiredEvent<T> extends Event<T> {

	private final String eventName;
	private final String reason;

	/**
	 * @param eventName fully qualified constant name, e.g.
	 *                  {@code EntitySleepEvents.START_SLEEPING}
	 * @param reason what the host is missing, stated concretely
	 */
	public UnwiredEvent(Class<T> listenerType, String eventName, String reason) {
		this.eventName = eventName;
		this.reason = reason;
		// A refusing event must never hand out a null invoker: a mod that READS the invoker instead of
		// registering a listener would get a NullPointerException per call (measured: 5128 on one client run,
		// none of them counted by any gate). See RefusingInvoker for what the stand-in does and why it does
		// not throw.
		this.invoker = net.fabricmc.fabric.impl.base.event.RefusingInvoker.create(listenerType, eventName,
				reason);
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
		return "UnwiredEvent[" + eventName + "]";
	}
}
