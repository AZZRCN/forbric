package dev.forbric.startupagent;

import java.lang.instrument.Instrumentation;

/**
 * Java agent that makes a fatal startup leave a durable, machine-readable record.
 *
 * <p>Why this is an agent and not a mod hook: the failure this exists for (2026-11-22, second
 * launch in a used game directory) ended in FML's own fatal error display. By then mod scanning
 * had already closed, no mod code was on the stack, and the process sat in
 * {@code ErrorDisplay.fatal} with no exception in any log. Anything that runs only as part of a
 * mod's lifecycle is therefore too late or not loaded at all. The JVM runs {@code premain}
 * before the game's main class, so this is the only layer that is present on every path that can
 * reach FML's display.
 *
 * <p>Two independent parts, deliberately separable:
 * <ol>
 *   <li><b>Instrumentation</b> of {@code net.neoforged.fml.startup.FatalErrorReporting} (and the
 *       display backstop). This is what records the throwable at the moment FML decides to show
 *       the fatal screen. It needs ASM, which the NeoForge launch classpath already contains.</li>
 *   <li><b>Uncaught handler + shutdown hook + start marker</b>, which need nothing but the JDK.
 *       They cover an exception that escapes a worker thread and leave a marker that lets the
 *       harness tell "started and died abruptly" from "never started".</li>
 * </ol>
 *
 * <p>Never throws: a recorder that can abort startup would be a worse defect than the one it
 * documents. Every failure here is swallowed after being reported on stderr.
 */
public final class StartupFailureAgent {
    private StartupFailureAgent() {}

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        try {
            StartupFailureRecorder.initialise(agentArgs);
            StartupFailureRecorder.writeStartMarker();
        } catch (Throwable t) {
            noise("initialise", t);
        }

        try {
            installInstrumentation(instrumentation);
        } catch (Throwable t) {
            noise("instrumentation", t);
        }

        try {
            // Runtime injection ledger. Off unless -Dforbric.injectionLedger=1 (or the matching
            // environment variable); when off, initialise() returns false and no transformer is
            // installed, so an ordinary launch is byte-for-byte unaffected.
            if (InjectionLedger.initialise(agentArgs)) {
                Class.forName("org.objectweb.asm.ClassReader");
                instrumentation.addTransformer(new InjectionLedgerTransformer(), false);
                Runtime.getRuntime().addShutdownHook(new Thread(InjectionLedger::writeSummary,
                        "forbric-injection-ledger-exit"));
            }
        } catch (Throwable t) {
            noise("injection-ledger", t);
        }

        try {
            // Optional in-game input / allowlisted screen dismissal. Off by default: initialise()
            // does nothing unless forbric.screenInput.autoDismiss or forbric.screenInput.script is
            // set on this run's command line. Kept in the SAME agent jar on purpose - one agent is
            // already attached to every harness launch, and a second -javaagent line would be one
            // more thing a launch could get wrong.
            ScreenInput.initialise(instrumentation, agentArgs);
        } catch (Throwable t) {
            noise("screen-input", t);
        }

        try {
            // Debug-only hybrid auto-dismisser for NON-OFFICIAL screens that block world entry.
            // Off by default: initialise() returns immediately unless
            // -Dforbric.debug.autodismiss=true was passed. It instruments Gui.setScreen only when
            // enabled, so an ordinary player launch is byte-for-byte unaffected.
            DebugAutoDismiss.initialise(instrumentation, agentArgs);
        } catch (Throwable t) {
            noise("debug-autodismiss", t);
        }

        try {
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                try {
                    StartupFailureRecorder.recordUncaught(error);
                } catch (Throwable ignored) {
                    // The record is best-effort; the trace below is the fallback.
                }
                try {
                    error.printStackTrace();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable t) {
            noise("uncaught-handler", t);
        }

        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    StartupFailureRecorder.writeExitMarker();
                } catch (Throwable ignored) {
                }
            }, "forbric-startup-record-exit"));
        } catch (Throwable t) {
            noise("shutdown-hook", t);
        }
    }

    /**
     * Installs the class transformer. Kept out of this class's constant pool on purpose: ASM is on
     * the NeoForge launch classpath, but a future launcher that omits it must degrade to the
     * JDK-only half of the agent instead of failing every launch with NoClassDefFoundError.
     */
    private static void installInstrumentation(Instrumentation instrumentation) throws Exception {
        Class.forName("org.objectweb.asm.ClassReader");
        FatalErrorClassTransformer transformer = new FatalErrorClassTransformer();
        instrumentation.addTransformer(transformer, false);

        // Host-shape repair, not fatal-error reporting: NeoForge ships Mixin 0.17.3, whose
        // IMixinConfigPlugin methods are abstract; Fabric ships 0.17.5, where they are default.
        // A plugin written for the latter dies with AbstractMethodError before any mod can help.
        // This has to be a premain transformer because an interface's schema cannot be
        // retransformed after it is defined. It is a no-op on a host that already has 0.17.5.
        instrumentation.addTransformer(new MixinPluginInterfaceTransformer(), false);

        // Host-shape repair, not fatal-error reporting: NeoForge's mixin service refuses a Fabric
        // enum extension when the target implements its own IExtensibleEnum marker, and that
        // refusal is exactly one method in the FML loader class below the Mixin service. Fabric's
        // own IFeatureValidator allows the extension, so this removes the host-only refusal while
        // leaving every check Mixin itself performs in place. See EnumExtensionValidatorTransformer.
        instrumentation.addTransformer(new EnumExtensionValidatorTransformer(), false);

        StartupFailureRecorder.noteInstrumentation("installed");
    }

    private static void noise(String where, Throwable t) {
        try {
            System.err.println("[forbric-startup-agent] " + where + " failed: " + t);
        } catch (Throwable ignored) {
        }
    }
}
