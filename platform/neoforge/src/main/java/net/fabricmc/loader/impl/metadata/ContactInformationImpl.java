package net.fabricmc.loader.impl.metadata;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import net.fabricmc.loader.api.metadata.ContactInformation;

/**
 * Immutable {@link ContactInformation} backed by a plain map.
 */
final class ContactInformationImpl implements ContactInformation {

	private final Map<String, String> map;

	ContactInformationImpl(Map<String, String> map) {
		this.map = map == null || map.isEmpty()
				? Map.of()
				: Collections.unmodifiableMap(new LinkedHashMap<>(map));
	}

	@Override
	public Optional<String> get(String key) {
		return Optional.ofNullable(map.get(key));
	}

	@Override
	public Map<String, String> asMap() {
		return map;
	}

	@Override
	public String toString() {
		return "ContactInformation" + map;
	}
}
