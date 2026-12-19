package net.fabricmc.loader.api.entrypoint;

/**
 * An entrypoint that runs just before the game is launched.
 *
 * <p>In {@code fabric.mod.json} this is the {@code preLaunch} key, and it runs for any
 * environment, normally several seconds before the {@code main}/{@code client}/{@code server}
 * entrypoints.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint}.
 */
@FunctionalInterface
public interface PreLaunchEntrypoint {
	/**
	 * Runs the entrypoint.
	 */
	void onPreLaunch();
}
