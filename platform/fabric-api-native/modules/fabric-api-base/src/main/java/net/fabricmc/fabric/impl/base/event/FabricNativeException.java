package net.fabricmc.fabric.impl.base.event;

/**
 * Thrown when a phase-ordering constraint or a listener registration is structurally
 * impossible.
 *
 * <p>Distinct from {@link IllegalArgumentException} on purpose, and used only where upstream
 * also throws: {@code EventFactory.createWithPhases} with a phase list that omits
 * {@link net.fabricmc.fabric.api.event.Event#DEFAULT_PHASE} or repeats a phase, and
 * {@code addPhaseOrdering} with the same phase on both sides.
 */
public class FabricNativeException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public FabricNativeException(String message) {
		super(message);
	}

	public FabricNativeException(String message, Throwable cause) {
		super(message, cause);
	}
}
