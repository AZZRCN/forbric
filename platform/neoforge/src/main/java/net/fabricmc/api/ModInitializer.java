package net.fabricmc.api;

/**
 * The {@code main} entrypoint of a Fabric mod.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.ModInitializer}.
 */
@FunctionalInterface
public interface ModInitializer {
	/**
	 * Runs the mod initializer.
	 */
	void onInitialize();
}
