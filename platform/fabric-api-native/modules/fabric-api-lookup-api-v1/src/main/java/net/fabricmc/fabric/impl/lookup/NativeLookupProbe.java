package net.fabricmc.fabric.impl.lookup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The lookup module's honesty ledger.
 *
 * <p>This module refuses nothing: its contract is three lookup registries plus a cache, all of it
 * ordinary Java over the host's own {@code Block}/{@code BlockEntityType}/{@code Item}/{@code
 * EntityType} types. What it cannot reproduce is one mixin, and the replacement is stronger than the
 * original rather than an approximation of it - see {@link net.fabricmc.fabric.impl.lookup.block.BlockApiCacheImpl}.
 * This class exists so the claim is written where a reader will find it, and so {@code
 * NativeBootstrap} prints it at install.
 */
public final class NativeLookupProbe {

	private static final Map<String, String> NOT_REPRODUCED = new LinkedHashMap<>();

	static {
		NOT_REPRODUCED.put("ServerLevelCache/never-mixed-in",
				"Upstream's ServerLevelMixin makes net.minecraft.server.level.ServerLevel implement"
						+ " net.fabricmc.fabric.impl.lookup.block.ServerLevelCache, giving each level a"
						+ " BlockPos -> weak BlockApiCache list that ServerBlockEntityEvents.BLOCK_ENTITY_LOAD and"
						+ " BLOCK_ENTITY_UNLOAD invalidate. Forbric does not patch Minecraft, so no host object"
						+ " implements it: an instanceof test is false and a cast throws ClassCastException - loudly"
						+ " and early, the same treatment EntityLoadData gets in fabric-lifecycle-events-v1 and"
						+ " FabricServerConfigurationPacketListenerImpl in fabric-networking-api-v1. The interface is"
						+ " still published because upstream publishes it in net.fabricmc.fabric.impl.lookup.block"
						+ " and a mod may reference the type. Note that reproducing the mixin would not even be"
						+ " possible here: registering those two events THROWS, because they are refused by name in"
						+ " fabric-lifecycle-events-v1 (NeoForge posts no per-block-entity load or unload event).");
		NOT_REPRODUCED.put("BlockApiCacheImpl/re-reads-the-level",
				"Because nothing can invalidate a cache, BlockApiCacheImpl.getBlockEntity() reads"
						+ " level.getBlockEntity(pos) on EVERY access and refreshes its memoised instance when the"
						+ " level's block entity changed. Observable consequence, stated exactly: the returned API"
						+ " object, the resolved provider and the arguments a provider sees are identical to"
						+ " upstream's in every case where upstream is correct, but the block-entity fetch is not"
						+ " memoised, so two calls to BlockApiCache.getBlockEntity() that straddle a change return two"
						+ " different objects where upstream would have returned the one it cached. Upstream's cache"
						+ " cannot return a stale entity either (that is what its listeners are for); this one cannot"
						+ " by construction.");
	}

	private NativeLookupProbe() {
	}

	public static List<String> declared() {
		return List.copyOf(NOT_REPRODUCED.keySet());
	}

	public static String report() {
		StringBuilder out = new StringBuilder();
		out.append("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-api-lookup-api-v1\n");

		for (Map.Entry<String, String> entry : NOT_REPRODUCED.entrySet()) {
			out.append("[Forbric]   DECLARED  ").append(entry.getKey()).append('\n');
			out.append("[Forbric]     ").append(entry.getValue()).append('\n');
		}

		return out.toString();
	}

	static void printOnShutdown() {
		System.out.println(report());
		System.out.flush();
	}

	static {
		Runtime.getRuntime().addShutdownHook(new Thread(NativeLookupProbe::printOnShutdown,
				"forbric-native-lookup-ledger"));
	}
}
