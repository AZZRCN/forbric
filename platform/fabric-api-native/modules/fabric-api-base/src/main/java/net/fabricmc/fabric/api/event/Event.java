package net.fabricmc.fabric.api.event;

import net.minecraft.resources.Identifier;

/**
 * Base class for Fabric's event implementations.
 *
 * <p><b>This is a native reimplementation.</b> Forbric does not load Fabric API's jars
 * (they carry fatal mixin losses against NeoForge-patched Minecraft; see
 * {@code JE26.2-lifecycle-interface-map.md} §7.1.13). This class reproduces the contract of
 * the upstream {@code fabric-api-base:2.0.4+ece063239c} {@code Event} in full, against the
 * real, deployed signatures.
 *
 * <h2>Contract, restated precisely</h2>
 * <ul>
 *   <li>{@link #invoker()} returns an object that hides every registered listener behind one
 *       instance of the listener type. Calling it dispatches to all of them.</li>
 *   <li>Listeners may additionally be registered into named <i>phases</i>. Phases exist so a
 *       mod can say "run me before the default listeners" without inventing a second event.
 *       Phase order is a topological order of the {@link #addPhaseOrdering} constraints, with
 *       ties broken by the phase identifier so the result is deterministic across runs.</li>
 *   <li>{@link #invoker()} is rebuilt on every registration. Callers read the field directly,
 *       so it is {@code volatile}: a registration on one thread must be visible to a
 *       dispatch on another.</li>
 *   <li>A cycle among phase orderings is <b>not</b> an error. Some constraints are respected
 *       and some ignored, and a warning is logged. That is upstream behaviour and it is
 *       reproduced here, because a mod that produces a cycle on Fabric must produce the same
 *       outcome here rather than a new failure mode.</li>
 * </ul>
 *
 * <h2>Why {@code Identifier} and not {@code ResourceLocation}</h2>
 * MC 26.2 renamed {@code ResourceLocation} to {@code net.minecraft.resources.Identifier}.
 * The deployed upstream jar resolves to {@code Identifier} (verified with {@code javap} on
 * {@code fabric-api-base-2.0.4+ece063239c.jar}), and {@link #DEFAULT_PHASE} is
 * {@code fabric:default}, also verified from that same jar. A mod compiled against upstream
 * therefore links against exactly the types used here.
 *
 * @param <T> The listener type.
 * @see EventFactory
 */
public abstract class Event<T> {
	/**
	 * The invoker field. Updated by the implementation to always refer to an instance
	 * containing all code that should be executed upon event emission.
	 *
	 * <p>{@code protected} rather than {@code private} because upstream declares it
	 * {@code protected}: a third-party {@link Event} subclass that writes it (which upstream
	 * documents as unsupported but does not prevent) must still link.
	 */
	protected volatile T invoker;

	/**
	 * Returns the invoker instance.
	 *
	 * <p>An "invoker" is an object which hides multiple registered listeners of type {@code T}
	 * under one instance of type {@code T}, executing them and leaving early as necessary.
	 *
	 * @return The invoker instance.
	 */
	public final T invoker() {
		return invoker;
	}

	/**
	 * Register a listener to the event, in the default phase.
	 *
	 * @param listener The desired listener.
	 */
	public abstract void register(T listener);

	/**
	 * The identifier of the default phase.
	 *
	 * <p>Value is {@code fabric:default}, matching upstream (verified from the deployed jar).
	 */
	public static final Identifier DEFAULT_PHASE = Identifier.fromNamespaceAndPath("fabric", "default");

	/**
	 * Register a listener to the event for the specified phase.
	 *
	 * <p>The default implementation ignores the phase and falls through to
	 * {@link #register(Object)}. This is not a shortcut: upstream declares it the same way, so
	 * that a third-party {@link Event} subclass written before phases existed still links and
	 * still registers. Overriding it — as the array-backed implementation does — is what makes
	 * phases real.
	 *
	 * @param phase Identifier of the phase this listener should be registered for. It will be
	 *              created if it did not exist yet.
	 * @param listener The desired listener.
	 */
	public void register(Identifier phase, T listener) {
		register(listener);
	}

	/**
	 * Request that listeners registered for one phase be executed before listeners registered
	 * for another phase.
	 *
	 * <p>Incompatible ordering constraints such as cycles lead to inconsistent behaviour: some
	 * constraints will be respected and some will be ignored, and a warning will be logged.
	 *
	 * <p>This method exists on the base class rather than only on the implementation for the
	 * same compatibility reason as {@link #register(Identifier, Object)}: it is a no-op here
	 * and real in the array-backed implementation.
	 *
	 * @param firstPhase The identifier of the phase that should run before the other.
	 * @param secondPhase The identifier of the phase that should run after the other.
	 */
	public void addPhaseOrdering(Identifier firstPhase, Identifier secondPhase) {
	}
}
