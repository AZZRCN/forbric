package dev.forbric.platform.neoforge.fabric;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * What the Fabric API shim needs to know about the host, supplied by the Forbric
 * runtime.
 *
 * <p><b>Frozen seam.</b> The shim ({@code net.fabricmc.*}) must answer questions
 * like "is mod X loaded" and "where is the config directory" without knowing
 * anything about NeoForge, FML, or how Forbric discovered the mods. The runtime
 * implements this interface and installs it through {@link FabricBridge}.
 */
public interface FabricRuntimeBridge {

    /** Every discovered Fabric mod, in load order. */
    List<FabricModHandle> mods();

    /** Look up one mod by id. */
    Optional<FabricModHandle> mod(String id);

    /** Whether a mod id was discovered. */
    default boolean isModLoaded(String id) {
        return mod(id).isPresent();
    }

    /** The game working directory (NeoForge's run directory). */
    Path gameDir();

    /** Directory where Fabric mods expect their config files. */
    Path configDir();

    /** Minecraft version as a string, for {@code FabricLoader.getRawGameVersion()}. */
    String gameVersion();

    /** The Fabric Loader version this shim claims compatibility with. */
    String loaderVersion();

    /** Always false here: Forbric is a production runtime, not a Fabric dev environment. */
    default boolean isDevelopmentEnvironment() {
        return false;
    }

    /** Which physical side the host is running on. */
    net.fabricmc.api.EnvType environmentType();

    /**
     * How many Fabric entrypoint (or runtime bootstrap) failures have been isolated so far.
     *
     * <p>Forbric deliberately continues after a Fabric entrypoint throws: the failure is logged as
     * {@code FORBRIC_FABRIC_FAILURE} and the launch goes on. The registry window needs this number
     * because an entrypoint that threw <b>after constructing</b> blocks/items/fluids but
     * <b>before registering</b> them leaves those objects' intrusive holders unbound, and a later
     * {@code MappedRegistry.freeze()} treats that as fatal. See
     * {@code BuiltInRegistryWindow#sweepUnregisteredHolders}.
     */
    default int failureCount() {
        return 0;
    }

    /**
     * The class loader that Fabric mod classes were defined in, if any.
     *
     * <p>Used for mixin/reflection hand-off; may be empty when no Fabric mod has
     * been loaded yet.
     */
    default Optional<ClassLoader> modClassLoader() {
        return Optional.empty();
    }

    /**
     * Adds a jar or directory to the class loader that defines Fabric mod classes.
     *
     * <p>This is Forbric's real equivalent of Fabric's
     * {@code FabricLauncher.addToClassPath(Path, String...)}. The runtime implements it by
     * appending a root to {@code FabricModClassLoader} and then making that root visible to the
     * loader that defines game classes ({@code ModuleClassLoader}) through the host's fallback seam.
     * Both halves are required: without the second, a class in the added jar that a game-class
     * patch needs is invisible and fails later as {@code NoClassDefFoundError}.
     *
     * <p>Deliberately not a no-op: a class that is added must actually become loadable, or a mod
     * that adds a jar and then uses it fails later with an unrecognisable
     * {@code ClassNotFoundException}. The default throws because a bridge that cannot perform the
     * add must say so; the Forbric runtime throws at this call when the host seam is unavailable or
     * the root's packages are already owned by a game module.
     */
    default void addToClassPath(Path path) {
        throw new UnsupportedOperationException(
                "FabricRuntimeBridge.addToClassPath is not implemented by this runtime, so "
                        + "FabricLauncher.addToClassPath cannot be honoured (path=" + path + ")");
    }
}
