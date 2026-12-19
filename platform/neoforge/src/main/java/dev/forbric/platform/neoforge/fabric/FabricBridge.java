package dev.forbric.platform.neoforge.fabric;

/**
 * Process-wide hand-off point between the Forbric runtime and the Fabric shim.
 *
 * <p><b>Frozen seam.</b> The shim lives under {@code net.fabricmc.*} and is
 * loaded by Fabric mods; it cannot be handed the runtime through a constructor,
 * because a Fabric mod may call {@code FabricLoader.getInstance()} at any point.
 * A single static holder is therefore the contract.
 *
 * <p>Failure philosophy: asking for the bridge before it is installed is a
 * <b>programming error</b> and must throw loudly. Fabric mods that silently see
 * a half-initialised loader produce impossible-to-diagnose behaviour.
 */
public final class FabricBridge {

    private static volatile FabricRuntimeBridge bridge;

    private FabricBridge() {
    }

    /** Install the runtime side. Called once by the Forbric runtime. */
    public static void install(FabricRuntimeBridge runtime) {
        if (runtime == null) {
            throw new NullPointerException("runtime");
        }
        bridge = runtime;
    }

    /** Whether a runtime has been installed. */
    public static boolean isInstalled() {
        return bridge != null;
    }

    /**
     * The installed runtime.
     *
     * @throws IllegalStateException if the compatibility runtime is not running
     */
    public static FabricRuntimeBridge get() {
        FabricRuntimeBridge current = bridge;
        if (current == null) {
            throw new IllegalStateException(
                    "Forbric Fabric compatibility runtime is not initialised; "
                            + "a Fabric mod tried to query the loader before Forbric loaded it");
        }
        return current;
    }

    /** Clear the bridge; only for tests. */
    public static void clear() {
        bridge = null;
    }
}
