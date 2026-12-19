package net.fabricmc.loader.impl.metadata;

import java.util.Optional;

import net.fabricmc.loader.api.metadata.ContactInformation;
import net.fabricmc.loader.api.metadata.Person;

/**
 * Immutable {@link Person}.
 *
 * <p>Fabric's {@code fabric.mod.json} accepts three author spellings — a bare string, the
 * {@code "Name <email>"} shorthand and an object with {@code name} plus {@code contact} — so
 * {@link #ofString(String)} performs the shorthand split here rather than in the caller.
 */
final class PersonImpl implements Person {

	private final String name;
	private final ContactInformation contact;

	PersonImpl(String name, ContactInformation contact) {
		this.name = name;
		this.contact = contact == null ? ContactInformation.EMPTY : contact;
	}

	/**
	 * Builds a person from the string form. {@code "Name <email>"} yields a person carrying an
	 * {@code email} contact entry, exactly as Fabric Loader parses it.
	 */
	static PersonImpl ofString(String raw) {
		String value = raw == null ? "" : raw.trim();

		int open = value.lastIndexOf('<');
		int close = value.lastIndexOf('>');

		if (open >= 0 && close > open) {
			String email = value.substring(open + 1, close).trim();
			String name = value.substring(0, open).trim();
			if (name.isEmpty()) name = email;
			return new PersonImpl(name, new ContactInformationImpl(java.util.Map.of("email", email)));
		}

		return new PersonImpl(value, ContactInformation.EMPTY);
	}

	@Override
	public String getName() {
		return name;
	}

	@Override
	public ContactInformation getContact() {
		return contact;
	}

	@Override
	public String toString() {
		return name;
	}

	/** Convenience for callers that want an {@link Optional} view. */
	Optional<String> contactValue(String key) {
		return contact.get(key);
	}
}
