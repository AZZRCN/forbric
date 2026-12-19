package net.fabricmc.api;

/**
 * The {@code server} entrypoint of a Fabric mod; runs only on {@link EnvType#SERVER}.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.DedicatedServerModInitializer}.
 */
@FunctionalInterface
public interface DedicatedServerModInitializer {
	/**
	 * Runs the mod initializer on the dedicated server environment.
	 */
	void onInitializeServer();
}
