package net.fabricmc.loader.api.metadata;

/**
 * Contact details of a mod or a person, keyed by contact type ({@code email},
 * {@code homepage}, {@code irc}, {@code sources}, {@code issues}, ...).
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.metadata.ContactInformation}.
 */
public interface ContactInformation {
	/**
	 * The empty contact information.
	 */
	ContactInformation EMPTY = new ContactInformation() {
		@Override
		public java.util.Optional<String> get(String key) {
			return java.util.Optional.empty();
		}

		@Override
		public java.util.Map<String, String> asMap() {
			return java.util.Collections.emptyMap();
		}
	};

	/**
	 * A single type of contact information.
	 *
	 * @param key the type of contact information
	 * @return the entry if present
	 */
	java.util.Optional<String> get(String key);

	/**
	 * All contact information as a map from contact type to value.
	 */
	java.util.Map<String, String> asMap();
}
