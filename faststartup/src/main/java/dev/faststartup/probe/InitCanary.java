package dev.faststartup.probe;

import dev.faststartup.util.FLog;
import dev.faststartup.util.Uptime;

/**
 * The observable-static-initialiser proof class.
 *
 * <p>It has a static initialiser that writes a flag into {@link CanaryState}
 * and logs {@code FASTSTARTUP_CANARY_INIT}. The warmer loads this class with
 * {@code Class.forName(name, false, loader)}. If the log contains the warm line
 * with {@code canaryInitialised=false} and the init line appears only later
 * (when the main thread calls {@link #touch()}), the warm phase provably did not
 * run static initialisers.
 */
public final class InitCanary {

    static {
        CanaryState.initialised = true;
        FLog.marker("CANARY_INIT", "class=dev.faststartup.probe.InitCanary uptimeMs="
                + Uptime.nowMs() + " thread=" + Thread.currentThread().getName());
    }

    private InitCanary() {}

    /** Calling this forces class initialisation (the positive control). */
    public static void touch() {
        // The static initialiser above has run by the time this method is entered.
    }
}
