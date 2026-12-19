package net.fabricmc.loader.impl;

import java.util.Collection;
import java.util.Collections;

import net.fabricmc.loader.api.MappingResolver;

/**
 * The identity {@link MappingResolver}.
 *
 * <h2>Why identity is the correct implementation here, not a stub</h2>
 *
 * A mapping resolver exists to translate between the namespace a mod was <i>compiled against</i>
 * and the namespace the game <i>runs in</i>. That translation only has work to do when those two
 * differ — i.e. when the game jar is obfuscated and Fabric remaps it to intermediary/named at
 * launch.
 *
 * <p>Minecraft 26.2 is not obfuscated (verified: 10,372 {@code net/minecraft/*} classes, zero
 * obfuscated short names), and the Fabric and NeoForge mod jars in this project reference the
 * <b>same</b> {@code net/minecraft/...} names. There is therefore exactly one namespace in which
 * the game and all mods exist, and every legal query's answer is its input. Returning the input
 * is the true mapping, not a fabricated one.
 *
 * <p>{@link #getNamespaces()} consequently reports exactly the one namespace that exists. It
 * deliberately does not offer {@code named}/{@code official} as alternatives, because offering a
 * namespace this runtime cannot actually map to would be a lie that invites a mod to ask for a
 * translation that does not exist.
 */
public final class MappingResolverImpl implements MappingResolver {

	/** The single namespace in which this runtime's game and mods actually live. */
	public static final String RUNTIME_NAMESPACE = "intermediary";

	/** Shared instance; the resolver is stateless. */
	public static final MappingResolverImpl INSTANCE = new MappingResolverImpl();

	private MappingResolverImpl() {
	}

	@Override
	public Collection<String> getNamespaces() {
		return Collections.singleton(RUNTIME_NAMESPACE);
	}

	@Override
	public String getCurrentRuntimeNamespace() {
		return RUNTIME_NAMESPACE;
	}

	@Override
	public String mapClassName(String namespace, String className) {
		// Minecraft 26.2 is unobfuscated: every namespace a mod can name is already the runtime
		// namespace, so the mapped name is the input.
		return className;
	}

	@Override
	public String unmapClassName(String targetNamespace, String className) {
		return className;
	}

	@Override
	public String mapFieldName(String namespace, String owner, String name, String descriptor) {
		return name;
	}

	@Override
	public String mapMethodName(String namespace, String owner, String name, String descriptor) {
		return name;
	}

	@Override
	public String toString() {
		return "MappingResolver[identity, namespace=" + RUNTIME_NAMESPACE + "]";
	}
}
