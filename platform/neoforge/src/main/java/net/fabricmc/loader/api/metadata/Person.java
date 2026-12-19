package net.fabricmc.loader.api.metadata;

/**
 * A person credited by a mod.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.metadata.Person}.
 */
public interface Person {
	/**
	 * The display name of the person.
	 */
	String getName();

	/**
	 * The contact information of the person.
	 */
	ContactInformation getContact();
}
