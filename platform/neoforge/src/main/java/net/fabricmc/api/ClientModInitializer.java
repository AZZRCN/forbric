package net.fabricmc.api;

/**
 * The {@code client} entrypoint of a Fabric mod; runs only on {@link EnvType#CLIENT}.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.ClientModInitializer}.
 */
@FunctionalInterface
public interface ClientModInitializer {
	/**
	 * Runs the mod initializer on the client environment.
	 */
	void onInitializeClient();
}
