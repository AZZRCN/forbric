package net.fabricmc.loader.api.metadata;

import net.fabricmc.api.EnvType;

/**
 * Which environment a whole mod is declared for ({@code environment} in
 * {@code fabric.mod.json}).
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.metadata.ModEnvironment}.
 */
public enum ModEnvironment {
	CLIENT,
	SERVER,
	UNIVERSAL;

	/** Whether this environment includes the given {@link EnvType}. */
	public boolean matches(EnvType type) {
		switch (this) {
		case CLIENT:
			return type == EnvType.CLIENT;
		case SERVER:
			return type == EnvType.SERVER;
		case UNIVERSAL:
			return true;
		default:
			return false;
		}
	}
}
