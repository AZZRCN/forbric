package net.fabricmc.loader.api;

import java.util.function.BiConsumer;

/**
 * Object share for inter-mod communication.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.ObjectShare}, and
 * fully implemented by Forbric ({@code net.fabricmc.loader.impl.ObjectShareImpl}): the store is
 * thread-safe, {@code putIfAbsent} is atomic, and {@link #whenAvailable} fires exactly once,
 * either immediately or on the thread that first supplies the value.
 */
public interface ObjectShare {
	/**
	 * The value for a key, or {@code null} if none. Keys are formatted {@code modid:subkey}.
	 */
	Object get(String key);

	/**
	 * Requests notification when a key/value becomes available.
	 *
	 * <p>If a value is already present the consumer is invoked directly; otherwise it is invoked
	 * on the thread that first calls one of the {@code put} methods for the key. The request
	 * acts only once.
	 */
	void whenAvailable(String key, BiConsumer<String, Object> consumer);

	/**
	 * Sets the value for a key.
	 *
	 * @return the previous value, or {@code null} if none
	 */
	Object put(String key, Object value);

	/**
	 * Sets the value for a key if there is not one yet; atomic.
	 *
	 * @return the previous value, or {@code null} if the entry changed
	 */
	Object putIfAbsent(String key, Object value);

	/**
	 * Removes the value for a key.
	 *
	 * @return the previous value, or {@code null} if none
	 */
	Object remove(String key);
}
