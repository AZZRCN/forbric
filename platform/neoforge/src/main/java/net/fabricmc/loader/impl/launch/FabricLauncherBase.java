package net.fabricmc.loader.impl.launch;

import java.nio.file.Path;
import java.util.Objects;

import dev.forbric.platform.neoforge.fabric.FabricBridge;

/**
 * Static entry point for {@link FabricLauncher}, ported only as far as one corpus mod needs it.
 *
 * <p>Fabric Loader's real {@code FabricLauncherBase} is an abstract class holding the launch
 * pipeline's static state: the launcher instance, launch properties, the mapping configuration
 * and Mixin bootstrapping. None of that state exists in Forbric, and inventing it would make a
 * mod believe it is talking to Fabric's launcher. This class therefore declares exactly one
 * member: {@link #getLauncher()}, with upstream's exact descriptor.
 *
 * <p>The returned launcher delegates {@link FabricLauncher#addToClassPath(Path, String...)} to
 * the live runtime through {@link FabricBridge#get()}, which is Forbric's real class loader. It
 * is a singleton because there is one runtime per process; {@code getLauncher()} does not return
 * {@code null} before the runtime is ready, but the first {@code addToClassPath} call throws
 * loudly in that case rather than pretending the add succeeded.
 *
 * <p>Everything else stays absent on purpose: {@code setLauncher}, {@code setProperties},
 * {@code getProperties}, {@code getClass}, {@code isDevelopment}, {@code getMappingConfiguration},
 * {@code handleFormattedException}, {@code setupUncaughtExceptionHandler},
 * {@code finishMixinBootstrapping} and {@code isMixinReady} are not declared. A mod that calls one
 * of them gets a {@link NoSuchMethodError}, which is the honest failure.
 */
public final class FabricLauncherBase {

	private static final FabricLauncher LAUNCHER = new ForbricFabricLauncher();

	private FabricLauncherBase() {
	}

	public static FabricLauncher getLauncher() {
		return LAUNCHER;
	}

	private static final class ForbricFabricLauncher implements FabricLauncher {
		@Override
		public void addToClassPath(Path path, String... allowedPrefixes) {
			Objects.requireNonNull(path, "path");

			// The runtime decides what "add a root now" means; this shim holds no classloader of
			// its own and no launch state. When the runtime is not installed this throws.
			FabricBridge.get().addToClassPath(path);
		}
	}
}
