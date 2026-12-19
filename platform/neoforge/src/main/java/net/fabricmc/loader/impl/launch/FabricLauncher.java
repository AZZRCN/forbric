package net.fabricmc.loader.impl.launch;

import java.nio.file.Path;

/**
 * Deliberately narrow view of Fabric Loader's {@code FabricLauncher}.
 *
 * <p>Only the one member the six-pack census found referenced is declared:
 * {@link #addToClassPath(Path, String...)}. Upstream's interface has fourteen methods that carry
 * the launch pipeline (mapping configuration, environment, class loading, bytecode access,
 * entrypoint, classpath). Forbric does not have that pipeline, so declaring those methods here
 * would either be dead surface or invite a fabricated answer. A mod that calls one of them must
 * get a loud {@link NoSuchMethodError}, not a silent default.
 *
 * <p>This interface exists so {@link FabricLauncherBase#getLauncher()} can return the exact
 * descriptor the bytecode expects; it is not a claim to be Fabric's launcher.
 */
public interface FabricLauncher {

	/**
	 * Adds a jar or directory to the class path used to load Fabric mod classes.
	 *
	 * <p>Forbric implements this by delegating to {@code FabricModClassLoader.addRoots} and then
	 * making the same root visible to FML's module class loader through the host's fallback seam
	 * ({@code ModuleClassLoader.setFallbackClassLoader}). Without the second half the jar would be
	 * visible only to Fabric mod classes, never to the loader that defines game classes, and a mod
	 * that adds a jar it then needs from a game-class patch would fail later with
	 * {@code NoClassDefFoundError}. If the host offers no seam, or the root's packages are already
	 * owned by a game module, the call throws at this point with a named diagnosis instead.
	 *
	 * <p>The {@code allowedPrefixes} argument is accepted for signature compatibility and is ignored:
	 * Forbric's class loader has no per-root package filter, so the whole jar becomes visible. That is
	 * a real behavioural difference from Fabric.
	 */
	void addToClassPath(Path path, String... allowedPrefixes);
}
