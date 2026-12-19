package net.fabricmc.loader.api;

/**
 * Thrown when a version or version predicate string cannot be parsed.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.VersionParsingException}.
 *
 * <p><b>Known deviation:</b> the real loader's class extends the deprecated
 * {@code net.fabricmc.loader.util.version.VersionParsingException}, which this shim does not
 * provide. Mod code that catches that deprecated supertype would therefore not match. Catching
 * {@code net.fabricmc.loader.api.VersionParsingException} directly — what essentially all mods
 * do — works identically.
 */
public class VersionParsingException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public VersionParsingException() {
		super();
	}

	public VersionParsingException(String message) {
		super(message);
	}

	public VersionParsingException(String message, Throwable cause) {
		super(message, cause);
	}

	public VersionParsingException(Throwable cause) {
		super(cause);
	}
}
