package net.fabricmc.fabric.impl.content.registry;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.mojang.datafixers.util.Pair;

import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;

/**
 * Storage for {@code TillableBlockRegistry}, plus the lookup the hoe hook uses.
 *
 * <h2>Why this exists instead of writing into {@code HoeItem.TILLABLES}</h2>
 * Measured 2026-10-24 in a live server: on this host {@code HoeItem.useOn} does not read that map at all.
 * Its bytecode begins with {@code BlockState.getToolModifiedState(context, ItemAbilities.HOE_TILL, false)}
 * and takes NeoForge's tool-action path; the {@code TILLABLES} field still exists, so the upstream-style
 * write compiles and lands in a real map that nothing reads. The same call path proved the difference:
 * vanilla dirt returned {@code InteractionResult.Success} and became farmland, a block registered through
 * the old code returned {@code InteractionResult.Pass} and stayed unchanged.
 *
 * <p>So the registry keeps its own map and {@code BlockStateExtensionTillableMixin} consults it from the
 * method the hoe actually calls. That hook lives in NeoForge's {@code IBlockStateExtension} default method,
 * which is the one place every block's tool-action query passes through.
 */
public final class TillableBlockRegistryImpl {
	private static final Map<Block, Pair<Predicate<UseOnContext>, Consumer<UseOnContext>>> TILLABLES =
			new IdentityHashMap<>();

	private TillableBlockRegistryImpl() {
	}

	public static void register(Block input, Predicate<UseOnContext> usagePredicate,
			Consumer<UseOnContext> tillingAction) {
		Objects.requireNonNull(input, "input block cannot be null");
		Objects.requireNonNull(usagePredicate, "usage predicate cannot be null");
		Objects.requireNonNull(tillingAction, "tilling action cannot be null");
		TILLABLES.put(input, Pair.of(usagePredicate, tillingAction));
	}

	/** The registered pair for a block, or {@code null}. */
	public static Pair<Predicate<UseOnContext>, Consumer<UseOnContext>> get(Block block) {
		return TILLABLES.get(block);
	}

	/** How many blocks are registered, for the module's own guards. */
	public static int size() {
		return TILLABLES.size();
	}
}
