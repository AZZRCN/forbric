package net.fabricmc.loader.impl.metadata;

import dev.forbric.json.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.fabricmc.loader.api.metadata.CustomValue;

/**
 * Immutable {@link CustomValue} tree built from a parsed {@code fabric.mod.json}.
 */
class CustomValueImpl implements CustomValue {

	private final Json.Value raw;
	private final Object converted;

	private CustomValueImpl(Json.Value raw, Object converted) {
		this.raw = raw;
		this.converted = converted;
	}

	/** Wraps one JSON value, converting nested containers eagerly. */
	static CustomValue of(Json.Value raw) {
		if (raw == null || raw instanceof Json.Value.Null) {
			return new CustomValueImpl(raw, null);
		}

		if (raw instanceof Json.Value.Obj obj) {
			Map<String, CustomValue> members = new LinkedHashMap<>();
			for (Map.Entry<String, Json.Value> entry : obj.members().entrySet()) {
				members.put(entry.getKey(), of(entry.getValue()));
			}
			return new CustomValueImpl(raw, new ObjValue(members));
		}

		if (raw instanceof Json.Value.Arr arr) {
			List<CustomValue> elements = new ArrayList<>(arr.size());
			for (Json.Value element : arr.elements()) {
				elements.add(of(element));
			}
			return new CustomValueImpl(raw, new ArrValue(elements));
		}

		if (raw instanceof Json.Value.Str s) {
			return new CustomValueImpl(raw, s.value());
		}

		if (raw instanceof Json.Value.Bool b) {
			return new CustomValueImpl(raw, b.value());
		}

		if (raw instanceof Json.Value.Num n) {
			String literal = n.literal();

			// Preserve integer-ness: a mod that reads a custom integer value and casts to
			// Integer/Long must not receive a Double silently.
			if (literal.indexOf('.') < 0 && literal.indexOf('e') < 0 && literal.indexOf('E') < 0) {
				try {
					return new CustomValueImpl(raw, Long.valueOf(literal));
				} catch (NumberFormatException e) {
					// falls through to the double form
				}
			}

			return new CustomValueImpl(raw, Double.valueOf(n.asDouble()));
		}

		return new CustomValueImpl(raw, null);
	}

	@Override
	public CvType getType() {
		if (converted instanceof ObjValue) return CvType.OBJECT;
		if (converted instanceof ArrValue) return CvType.ARRAY;
		if (converted instanceof String) return CvType.STRING;
		if (converted instanceof Number) return CvType.NUMBER;
		if (converted instanceof Boolean) return CvType.BOOLEAN;
		return CvType.NULL;
	}

	@Override
	public CvObject getAsObject() {
		if (!(converted instanceof ObjValue)) {
			throw new ClassCastException("Cannot cast value of type " + getType() + " to OBJECT");
		}
		return (ObjValue) converted;
	}

	@Override
	public CvArray getAsArray() {
		if (!(converted instanceof ArrValue)) {
			throw new ClassCastException("Cannot cast value of type " + getType() + " to ARRAY");
		}
		return (ArrValue) converted;
	}

	@Override
	public String getAsString() {
		if (!(converted instanceof String)) {
			throw new ClassCastException("Cannot cast value of type " + getType() + " to STRING");
		}
		return (String) converted;
	}

	@Override
	public Number getAsNumber() {
		if (!(converted instanceof Number)) {
			throw new ClassCastException("Cannot cast value of type " + getType() + " to NUMBER");
		}
		return (Number) converted;
	}

	@Override
	public boolean getAsBoolean() {
		if (!(converted instanceof Boolean)) {
			throw new ClassCastException("Cannot cast value of type " + getType() + " to BOOLEAN");
		}
		return (Boolean) converted;
	}

	@Override
	public String toString() {
		return raw == null ? "null" : raw.toJson();
	}

	private static final class ObjValue extends CustomValueImpl implements CustomValue.CvObject {
		private final Map<String, CustomValue> members;

		ObjValue(Map<String, CustomValue> members) {
			super(null, null);
			this.members = Collections.unmodifiableMap(members);
		}

		@Override
		public CvType getType() {
			return CvType.OBJECT;
		}

		@Override
		public CvObject getAsObject() {
			return this;
		}

		@Override
		public int size() {
			return members.size();
		}

		@Override
		public boolean containsKey(String key) {
			return members.containsKey(key);
		}

		@Override
		public CustomValue get(String key) {
			return members.get(key);
		}

		@Override
		public Iterator<Map.Entry<String, CustomValue>> iterator() {
			return members.entrySet().iterator();
		}
	}

	private static final class ArrValue extends CustomValueImpl implements CustomValue.CvArray {
		private final List<CustomValue> elements;

		ArrValue(List<CustomValue> elements) {
			super(null, null);
			this.elements = Collections.unmodifiableList(elements);
		}

		@Override
		public CvType getType() {
			return CvType.ARRAY;
		}

		@Override
		public CvArray getAsArray() {
			return this;
		}

		@Override
		public int size() {
			return elements.size();
		}

		@Override
		public CustomValue get(int index) {
			return elements.get(index);
		}

		@Override
		public Iterator<CustomValue> iterator() {
			return elements.iterator();
		}
	}
}
