package dev.faststartup.probe;

/**
 * Plain state holder for the canary. It deliberately has no static initialiser
 * of its own, so reading {@link #initialised} from the warm phase cannot itself
 * trigger the canary's initialiser.
 */
public final class CanaryState {

    public static volatile boolean initialised = false;

    private CanaryState() {}
}
