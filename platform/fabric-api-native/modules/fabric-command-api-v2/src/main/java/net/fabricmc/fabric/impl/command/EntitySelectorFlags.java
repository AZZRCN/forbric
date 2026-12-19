package net.fabricmc.fabric.impl.command;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import net.minecraft.resources.Identifier;

/**
 * The identity-keyed flag store behind {@code FabricEntitySelectorParser}'s default methods.
 *
 * <h2>Why a map and not a field</h2>
 * {@code EntitySelectorParser} cannot be given a field by a class tweaker (a tweaker widens and
 * injects interfaces; it cannot add members), and the mixin route is exactly the
 * dropped-{@code @Unique}-initialiser defect recorded in
 * {@code FabricEntitySelectorParser}'s Javadoc. A weak, identity-keyed map attached to the
 * interface gives the same per-instance set without adding a member to a Minecraft class and
 * without relying on Mixin to write an initialiser.
 *
 * <p>Keys are held weakly, and no value references its key, so a parser that goes out of scope
 * takes its flags with it. {@code EntitySelectorParser} does not override {@code equals} or
 * {@code hashCode}, so the map's key equality is the identity a field would have had.
 */
public final class EntitySelectorFlags {
	private static final Map<Object, Set<Identifier>> FLAGS =
			Collections.synchronizedMap(new WeakHashMap<>());

	private EntitySelectorFlags() {
	}

	/** Adds or removes {@code key} for {@code parser}. */
	public static void set(Object parser, Identifier key, boolean value) {
		synchronized (FLAGS) {
			if (value) {
				FLAGS.computeIfAbsent(parser, unused -> new HashSet<>()).add(key);
			} else {
				Set<Identifier> flags = FLAGS.get(parser);

				if (flags != null) {
					flags.remove(key);
				}
			}
		}
	}

	/** Whether {@code key} is currently set on {@code parser}. */
	public static boolean get(Object parser, Identifier key) {
		synchronized (FLAGS) {
			Set<Identifier> flags = FLAGS.get(parser);
			return flags != null && flags.contains(key);
		}
	}
}
