package net.fabricmc.api;

/**
 * Which physical side the game is running on.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.api.EnvType}. A Fabric
 * mod compiled against the real loader references this type by binary name; getting the
 * enum constant order or names wrong would produce a {@code NoSuchFieldError} at runtime.
 */
public enum EnvType {
	/**
	 * The client environment: full client, integrated server and datagen logic.
	 */
	CLIENT,
	/**
	 * The dedicated server environment.
	 */
	SERVER
}
