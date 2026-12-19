package net.fabricmc.loader.impl;

import java.util.List;
import java.util.Optional;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;

/**
 * {@link EntrypointContainer} over one {@code fabric.mod.json} entrypoint declaration.
 *
 * <p>The instance is created lazily on the first {@link #getEntrypoint()} call and cached, which
 * is what Fabric Loader's own container does and what mods that call
 * {@code getEntrypointContainers(...)} and only then invoke some of them rely on.
 */
public final class EntrypointContainerImpl<T> implements EntrypointContainer<T> {

	private final ModContainer provider;
	private final Class<T> type;
	private final String definition;

	private volatile T instance;

	public EntrypointContainerImpl(ModContainer provider, Class<T> type, Object instance, String definition) {
		this.provider = provider;
		this.type = type;
		this.definition = definition;
		set(instance);
	}

	private void set(Object value) {
		if (value != null) {
			this.instance = type.cast(value);
		}
	}

	@Override
	public T getEntrypoint() {
		T local = instance;

		if (local == null) {
			throw new IllegalStateException("Entrypoint " + definition
					+ " has no instance in Forbric's Fabric compatibility layer");
		}

		return local;
	}

	@Override
	public ModContainer getProvider() {
		return provider;
	}

	@Override
	public String getDefinition() {
		return definition;
	}

	/** Optional view used by callers that want to tolerate a missing instance. */
	Optional<T> instance() {
		return Optional.ofNullable(instance);
	}

	@Override
	public String toString() {
		return definition;
	}
}
