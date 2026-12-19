package net.fabricmc.loader.api;

/**
 * Thrown when a {@link LanguageAdapter} cannot create an object from a notation.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.LanguageAdapterException}.
 */
@SuppressWarnings("serial")
public class LanguageAdapterException extends Exception {

	public LanguageAdapterException(String s) {
		super(s);
	}

	public LanguageAdapterException(Throwable t) {
		super(t);
	}

	public LanguageAdapterException(String s, Throwable t) {
		super(s, t);
	}
}
