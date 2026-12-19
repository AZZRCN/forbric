package net.fabricmc.loader.impl;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

import net.fabricmc.loader.api.ObjectShare;

/**
 * Thread-safe {@link ObjectShare}, matching Fabric Loader's semantics:
 *
 * <ul>
 *   <li>values are stored in a {@link ConcurrentHashMap}, so {@code put}/{@code putIfAbsent}/
 *       {@code remove} are atomic;</li>
 *   <li>{@link #whenAvailable(String, BiConsumer)} fires the consumer directly when the key is
 *       already present, otherwise exactly once on the first {@code put} of that key, on the
 *       thread that performed the {@code put};</li>
 *   <li>a request only ever acts once, even if the value is later replaced.</li>
 * </ul>
 */
public final class ObjectShareImpl implements ObjectShare {

	private final Map<String, Object> values = new ConcurrentHashMap<>();
	private final Map<String, BiConsumer<String, Object>> requests = new ConcurrentHashMap<>();

	@Override
	public Object get(String key) {
		return values.get(key);
	}

	@Override
	public void whenAvailable(String key, BiConsumer<String, Object> consumer) {
		if (key == null) {
			throw new NullPointerException("key");
		}
		if (consumer == null) {
			throw new NullPointerException("consumer");
		}

		Object current = values.get(key);

		if (current != null) {
			consumer.accept(key, current);
			return;
		}

		BiConsumer<String, Object> previous = requests.putIfAbsent(key, consumer);

		if (previous != null) {
			throw new IllegalStateException("Object share already has a whenAvailable request for key '" + key + "'");
		}

		// A value may have appeared between the read above and the registration; re-check so the
		// request can never be left stranded.
		Object raced = values.get(key);

		if (raced != null) {
			BiConsumer<String, Object> registered = requests.remove(key);
			if (registered != null) registered.accept(key, raced);
		}
	}

	@Override
	public Object put(String key, Object value) {
		if (key == null) {
			throw new NullPointerException("key");
		}
		if (value == null) {
			throw new NullPointerException("value");
		}

		Object previous = values.put(key, value);

		if (previous == null) {
			BiConsumer<String, Object> request = requests.remove(key);
			if (request != null) request.accept(key, value);
		}

		return previous;
	}

	@Override
	public Object putIfAbsent(String key, Object value) {
		if (key == null) {
			throw new NullPointerException("key");
		}
		if (value == null) {
			throw new NullPointerException("value");
		}

		Object previous = values.putIfAbsent(key, value);

		if (previous == null) {
			BiConsumer<String, Object> request = requests.remove(key);
			if (request != null) request.accept(key, value);
		}

		return previous;
	}

	@Override
	public Object remove(String key) {
		return values.remove(key);
	}

	@Override
	public String toString() {
		return "ObjectShare" + values;
	}
}
