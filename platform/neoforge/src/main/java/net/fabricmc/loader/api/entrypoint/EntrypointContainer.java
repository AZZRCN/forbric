package net.fabricmc.loader.api.entrypoint;

import net.fabricmc.loader.api.ModContainer;

/**
 * An entrypoint instance paired with the mod that provided it.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.entrypoint.EntrypointContainer}, including the
 * {@code getDefinition()} default that returns {@code ""}.
 *
 * @param <T> the entrypoint type
 */
public interface EntrypointContainer<T> {
	/**
	 * The entrypoint instance.
	 */
	T getEntrypoint();

	/**
	 * The mod that provided this entrypoint.
	 */
	ModContainer getProvider();

	/**
	 * A string representation of the entrypoint's definition.
	 */
	default String getDefinition() {
		return "";
	}
}
