package net.fabricmc.loader.api;

/**
 * Thrown when an entrypoint declaration cannot be turned into an object.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.EntrypointException}.
 */
@SuppressWarnings("serial")
public class EntrypointException extends RuntimeException {

	private final String key;

	/**
	 * @deprecated Fabric marks this constructor deprecated for internal use.
	 */
	@Deprecated
	public EntrypointException(String key, Throwable cause) {
		super("Exception while loading entries for entrypoint '" + key + "'!", cause);
		this.key = key;
	}

	/**
	 * @deprecated Fabric marks this constructor deprecated for internal use.
	 */
	@Deprecated
	public EntrypointException(String key, String causingMod, Throwable cause) {
		super("Exception while loading entries for entrypoint '" + key + "' provided by '" + causingMod + "'", cause);
		this.key = key;
	}

	/**
	 * @deprecated Fabric marks this constructor deprecated for internal use.
	 */
	@Deprecated
	public EntrypointException(String s) {
		super(s);
		this.key = "";
	}

	/**
	 * @deprecated Fabric marks this constructor deprecated for internal use.
	 */
	@Deprecated
	public EntrypointException(Throwable t) {
		super(t);
		this.key = "";
	}

	/**
	 * The entrypoint key in which the exception arose.
	 */
	public String getKey() {
		return key;
	}
}
