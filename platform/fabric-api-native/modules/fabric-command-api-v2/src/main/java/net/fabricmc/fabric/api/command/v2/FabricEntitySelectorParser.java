package net.fabricmc.fabric.api.command.v2;

import net.fabricmc.fabric.impl.command.EntitySelectorFlags;
import net.minecraft.resources.Identifier;

/**
 * The per-parser flag store the entity-selector option API is built on, mixed into
 * {@code EntitySelectorParser} by this module's class tweaker.
 *
 * <h2>What upstream does, and why it is not done that way here</h2>
 * Upstream ships {@code EntitySelectorParserMixin}, which declares
 * {@code @Unique private final Set<Identifier> flags} and implements both methods against it.
 * Measured from the deployed upstream jar, the initialiser is compiled into the <b>mixin's own
 * constructor</b>:
 *
 * <pre>
 *   public EntitySelectorParserMixin();
 *      0: aload_0
 *      1: invokespecial java/lang/Object."&lt;init&gt;"()V
 *      4: aload_0
 *      5: new           java/util/HashSet
 *      8: dup
 *      9: invokespecial java/util/HashSet."&lt;init&gt;"()V
 *     12: putfield      flags:Ljava/util/Set;
 *     15: return
 * </pre>
 *
 * That is defect shape 1 of this project, measured twice already
 * ({@code fabric-registry-sync-v0}'s {@code MappedRegistryMixin},
 * {@code fabric-creative-tab-api-v1}): a {@code @Unique} instance field's initialiser is merged
 * into the target as a field but the initialiser is <b>not written</b> on this host, so
 * {@code flags} would stay {@code null} and every {@code /execute ... @e[my_option=...]}:{@code }
 * parse of a non-repeatable option would throw {@code NullPointerException} naming
 * {@code EntitySelectorParserMixin} and nothing else. The mixin's own class file even carries the
 * field's initialiser in its constructor, which is what Mixin would have to copy and (per the
 * Mixin build this host deploys) does not.
 *
 * <p>So this module ships <b>no</b> such mixin. The flag store lives behind the interface's
 * default methods, keyed weakly and by identity on the parser instance. The observable contract is
 * identical — one set of identifiers per parser, per option — and it holds for
 * {@code EntitySelectorParser} and for any class that implements the interface directly. The one
 * widening is explicit and named: upstream's defaults throw
 * {@code UnsupportedOperationException("Implemented via mixin")} for an implementor that is not
 * the game's parser, and these do not.
 */
public interface FabricEntitySelectorParser {
	default void setCustomFlag(Identifier key, boolean value) {
		EntitySelectorFlags.set(this, key, value);
	}

	default boolean getCustomFlag(Identifier key) {
		return EntitySelectorFlags.get(this, key);
	}
}
