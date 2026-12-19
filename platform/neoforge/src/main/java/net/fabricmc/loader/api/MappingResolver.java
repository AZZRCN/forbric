package net.fabricmc.loader.api;

import java.util.Collection;

/**
 * Resolves class, field and method names between mapping namespaces.
 *
 * <p>Signature-identical to Fabric Loader's {@code net.fabricmc.loader.api.MappingResolver}.
 *
 * <p>Forbric supplies {@code net.fabricmc.loader.impl.MappingResolverImpl}, an <b>identity</b>
 * resolver. That is the honest implementation for this host: Minecraft 26.2 is not obfuscated
 * and Fabric/NeoForge mods reference the same {@code net/minecraft/...} names, so there is only
 * one namespace and every legal query's answer is its input. See that class for the full
 * reasoning.
 */
public interface MappingResolver {
	/**
	 * All available mapping namespaces in the loaded instance.
	 */
	Collection<String> getNamespaces();

	/**
	 * The namespace the game is currently running in.
	 */
	String getCurrentRuntimeNamespace();

	/**
	 * Maps a class name into the runtime namespace.
	 *
	 * @return the mapped name, or {@code className} if no mapping is present
	 */
	String mapClassName(String namespace, String className);

	/**
	 * Unmaps a class name from the runtime namespace.
	 *
	 * @return the mapped name, or {@code className} if no mapping is present
	 */
	String unmapClassName(String targetNamespace, String className);

	/**
	 * Maps a field name into the runtime namespace.
	 *
	 * @return the mapped name, or {@code name} if no mapping is present
	 */
	String mapFieldName(String namespace, String owner, String name, String descriptor);

	/**
	 * Maps a method name into the runtime namespace.
	 *
	 * @return the mapped name, or {@code name} if no mapping is present
	 */
	String mapMethodName(String namespace, String owner, String name, String descriptor);
}
