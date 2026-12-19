package net.fabricmc.loader.api.metadata;

import java.util.Map;

/**
 * A custom value declared in {@code fabric.mod.json} under a mod-specific key.
 *
 * <p>Signature-identical to Fabric Loader's
 * {@code net.fabricmc.loader.api.metadata.CustomValue}.
 */
public interface CustomValue {
	/**
	 * The type of the value.
	 */
	CvType getType();

	/**
	 * This value as a {@link CvType#OBJECT}.
	 *
	 * @throws ClassCastException if this value is not an object
	 */
	CvObject getAsObject();

	/**
	 * This value as a {@link CvType#ARRAY}.
	 *
	 * @throws ClassCastException if this value is not an array
	 */
	CvArray getAsArray();

	/**
	 * This value as a {@link CvType#STRING}.
	 *
	 * @throws ClassCastException if this value is not a string
	 */
	String getAsString();

	/**
	 * This value as a {@link CvType#NUMBER}.
	 *
	 * @throws ClassCastException if this value is not a number
	 */
	Number getAsNumber();

	/**
	 * This value as a {@link CvType#BOOLEAN}.
	 *
	 * @throws ClassCastException if this value is not a boolean
	 */
	boolean getAsBoolean();

	/**
	 * An {@link CvType#OBJECT} value.
	 */
	interface CvObject extends CustomValue, Iterable<Map.Entry<String, CustomValue>> {
		/** The number of key-value pairs. */
		int size();

		/** Whether {@code key} is present. */
		boolean containsKey(String key);

		/** The value for {@code key}, or {@code null} if absent. */
		CustomValue get(String key);
	}

	/**
	 * An {@link CvType#ARRAY} value.
	 */
	interface CvArray extends CustomValue, Iterable<CustomValue> {
		/** The number of values. */
		int size();

		/** The value at {@code index}. */
		CustomValue get(int index);
	}

	/**
	 * The possible types of a custom value.
	 */
	enum CvType {
		OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL;
	}
}
