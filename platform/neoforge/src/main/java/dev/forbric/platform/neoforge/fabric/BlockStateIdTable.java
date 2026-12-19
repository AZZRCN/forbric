package dev.forbric.platform.neoforge.fabric;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Rebuilds {@code Block.BLOCK_STATE_REGISTRY} from the BLOCK registry every time that registry is baked,
 * so a block state's wire id is a function of the registry's content and order - and of nothing else.
 *
 * <h2>The defect this fixes (measured 2026-11-23, round trip crash)</h2>
 * A Forbric client joining a Forbric dedicated server was kicked on the server's first block update with
 * {@code IdMap.byIdOrThrow(97098)} / {@code No value with id 97098}. The two ends' registries were
 * <b>identical</b> - measured by the id census on both ends: {@code block=1196}, {@code item=1537},
 * {@code entity_type=158}, ... every registry the same size and the same SHA-256, and the same 32,366
 * block states. Only the block-state <b>id table</b> disagreed:
 *
 * <pre>
 *   server: size=32366 maxId=129463     (exactly 4 x 32366 - 1)
 *   client: size=32366 maxId=32365      (1 x 32366 - 1)
 * </pre>
 *
 * <p>{@code 97098 = 3 * 32366 + 0}: the server sent the <b>fourth</b> id pass's number for
 * {@code minecraft:air}. The mechanism is the host's own:
 * {@code Block.BLOCK_STATE_REGISTRY} is NeoForge's {@code ClearableObjectIntIdentityMap}, seeded by
 * {@code NeoForgeRegistryCallbacks.BlockCallbacks.onBake}, which loops the BLOCK registry and calls
 * {@code IdMapper.add(state)} for every state. {@code add} always appends
 * ({@code addMapping(state, nextId++)}) and <b>never</b> checks whether the state is already mapped, so
 * every <b>bake</b> of that one registry appends one more full pass over the same 32,366 states and
 * rewrites each state's id to the new pass's number.
 *
 * <h2>Why this host bakes that registry more than once, and why the two ends differ</h2>
 * Measured with the id census's bake tracer, which prints the count and the caller at every freeze of the
 * BLOCK registry:
 *
 * <ul>
 *   <li>{@code Bootstrap.bootStrap()} - pass 1 on both sides.</li>
 *   <li>{@code dev.forbric.platform.neoforge.fabric.BuiltInRegistryWindow.freezeEachRegistry} - once per
 *       Fabric entrypoint drive, because that window reopens the registries for the drive and re-closes
 *       them at the end. Three drives on each side.</li>
 *   <li>{@code Minecraft.handler$...$afterModInit} (this platform's client anchor) -
 *       {@code BuiltInRegistries.bootStrap()} again, one more pass on the client only.</li>
 *   <li>{@code RegistryManager.applySnapshot} - a final unfreeze/freeze pair that <b>clears</b> the map
 *       before baking, which is why the client ended on pass 1 while the server ended on pass 4.</li>
 * </ul>
 *
 * <p>So the two ends ran the same registration code, produced the same registries, and still disagreed:
 * the id table is a function of the <b>freeze history</b>, and the freeze history of a dedicated server
 * and of a client are not the same, by design.
 *
 * <h2>Why the repair is "rebuild", not "skip the extra bakes"</h2>
 * The number of bakes is not something either end can keep in step, so what is restored is the invariant
 * vanilla has by construction: a state's id is its position in the one table built from the registry. The
 * table is rebuilt from the registry on every bake. Afterwards {@code maxId == size - 1} on both ends,
 * and a state's id does not depend on how many times anything was frozen. That also removes the same
 * hazard for a mod that registers a block from inside the registry window: its ids are its registry
 * positions, not its positions plus three passes.
 *
 * <h2>What it touches, and what it refuses to do</h2>
 * It rebuilds the map <b>in place</b> - the instance is {@code Block.BLOCK_STATE_REGISTRY} itself, a
 * {@code public static final} field, so replacing it is not an option and is not attempted. The three
 * pieces of state it resets are the {@code IdMapper}'s own ({@code nextId}, {@code tToId}, {@code idToT});
 * {@code add(state)} then assigns the canonical ids in registry order. Nothing else about the map, the
 * registry or any callback is touched, and no id is invented: the states are the registry's own, and the
 * order is the registry's order (the same order the host's own bake callback iterates).
 *
 * <p>If the map's internals cannot be reached (a future host renaming {@code IdMapper}'s fields), this
 * reports {@link #REBUILD_UNAVAILABLE} once and leaves the host's behaviour untouched, rather than
 * half-rebuilding a table.
 */
public final class BlockStateIdTable {

	/** Printed once when the map's state cannot be reached, so a silent degradation is impossible. */
	public static final String REBUILD_UNAVAILABLE = "FORBRIC-BLOCKSTATE-TABLE-REBUILD-UNAVAILABLE";

	private static volatile boolean unavailableReported;
	private static volatile boolean rebuiltOnce;

	private BlockStateIdTable() {
	}

	/**
	 * Called from the {@code MappedRegistry.freeze} TAIL hook when the registry being baked is
	 * {@code BuiltInRegistries.BLOCK}, i.e. after the host's own bake callback has (re-)appended its pass.
	 *
	 * @return the number of states assigned canonical ids, or {@code -1} if the rebuild was unavailable
	 */
	public static int rebuildFromRegistry() {
		try {
			List<BlockState> canonical = new ArrayList<>();

			for (Block block : BuiltInRegistries.BLOCK) {
				for (BlockState state : block.getStateDefinition().getPossibleStates()) {
					canonical.add(state);
				}
			}

			if (canonical.isEmpty()) {
				// An empty BLOCK registry: nothing to assign, and clearing the table would be a change
				// rather than a rebuild.
				return 0;
			}

			IdMapper<BlockState> map = Block.BLOCK_STATE_REGISTRY;
			int previousCapacity = reset(map);

			for (BlockState state : canonical) {
				map.add(state);
			}

			// The interesting case is a table that had been extended past its own content by repeated
			// bakes; that is what made two ends with identical registries disagree.
			boolean wasNonCanonical = previousCapacity != canonical.size();

			if (!rebuiltOnce || wasNonCanonical) {
				rebuiltOnce = true;
				System.out.println("[Forbric] BLOCK-STATE-TABLE rebuilt from the BLOCK registry: states="
						+ canonical.size() + " maxId=" + (canonical.size() - 1)
						+ (wasNonCanonical
								? " (the table had answered for " + previousCapacity + " ids: repeated bakes had"
										+ " assigned every state more than once, so a state's id depended on how"
										+ " many times the registry was frozen; every state now has its registry"
										+ " position as its id)"
								: ""));
			}

			return canonical.size();
		} catch (Throwable t) {
			reportUnavailable(t);
			return -1;
		}
	}

	/**
	 * Empties the {@code IdMapper} in place: its next-id counter, its state-to-id map and its id-to-state
	 * list, all of which {@code add} appends to. Three fields, reached by reflection because the instance
	 * belongs to the host and cannot be replaced; every name is a field {@code IdMapper} declares itself.
	 *
	 * @return the id capacity the table had before the reset ({@code idToT.size()}), so the caller can say
	 *         whether the ids it is replacing were already wrong
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static int reset(IdMapper<BlockState> map) throws ReflectiveOperationException {
		Field nextId = IdMapper.class.getDeclaredField("nextId");
		Field tToId = IdMapper.class.getDeclaredField("tToId");
		Field idToT = IdMapper.class.getDeclaredField("idToT");
		nextId.setAccessible(true);
		tToId.setAccessible(true);
		idToT.setAccessible(true);

		int previousCapacity = ((List) idToT.get(map)).size();
		((Map) tToId.get(map)).clear();
		((List) idToT.get(map)).clear();
		nextId.setInt(map, 0);
		return previousCapacity;
	}

	private static void reportUnavailable(Throwable t) {
		if (unavailableReported) {
			return;
		}

		unavailableReported = true;
		System.out.println("[Forbric] " + REBUILD_UNAVAILABLE + ": " + t.getClass().getName() + ": "
				+ t.getMessage() + " -- Block.BLOCK_STATE_REGISTRY keeps the host's own multi-pass table, so a"
				+ " state's wire id may differ between two ends with identical registries");
	}
}
