package net.fabricmc.loader.api;

import net.fabricmc.loader.impl.LanguageAdapters;

/**
 * Creates objects from arbitrary entrypoint notations.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.LanguageAdapter}.
 *
 * <p><b>Forbric note:</b> {@link #getDefault()} in real Fabric returns the loader's own
 * {@code DefaultLanguageAdapter}. Forbric supplies an equivalent implementation
 * ({@code net.fabricmc.loader.impl.LanguageAdapters}) that supports all three default notations
 * — a no-arg constructor, a {@code Class::FIELD} reference and a {@code Class::method}
 * reference. Custom adapters declared by a mod in {@code languageAdapters} are <b>not</b>
 * loaded by Forbric; entrypoints that name one fail loudly through
 * {@code FabricLoader.getEntrypoints} rather than being skipped.
 */
public interface LanguageAdapter {
	/**
	 * An instance of the default language adapter.
	 */
	static LanguageAdapter getDefault() {
		return new DefaultAdapter();
	}

	/**
	 * Creates an object of {@code type} from an arbitrary string declaration.
	 *
	 * @param mod   the mod the object belongs to
	 * @param value the string declaration of the object
	 * @param type  the type the created object must be an instance of
	 * @throws LanguageAdapterException if a problem arises during creation
	 */
	<T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException;

	/** The default adapter's {@link LanguageAdapter} binding. */
	final class DefaultAdapter implements LanguageAdapter {
		@Override
		public <T> T create(ModContainer mod, String value, Class<T> type) throws LanguageAdapterException {
			return LanguageAdapters.create(mod, value, type);
		}
	}
}
