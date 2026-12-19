package net.fabricmc.fabric.impl.transfer;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidStorage;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariantAttributes;
import net.fabricmc.fabric.api.transfer.v1.item.ItemStorage;

/**
 * This module's Fabric {@code main} entrypoint, driven by Forbric's runtime at node P09.
 *
 * <p>Upstream's {@code fabric-transfer-api-v1} declares <b>no entrypoint at all</b>: its whole
 * wiring lives in static initialisers ({@code ItemStorage}'s and {@code FluidStorage}'s fallback
 * registrations, {@code BlockApiCacheImpl}'s invalidation listeners), which run on whichever thread
 * first touches the class. Reproducing that part is not possible and not desirable here - the
 * static listener registration in {@code BlockApiCacheImpl} is deliberately gone, because the two
 * events it registered are refused by name in {@code fabric-lifecycle-events-v1}. So this class
 * exists to do three things that must happen at a known moment:
 *
 * <ol>
 *   <li><b>Force this module's own static registration to happen first.</b> {@code ItemStorage},
 *       {@code FluidStorage} and {@code FluidVariantAttributes} each register defaults in a static
 *       initialiser. Initialising them here means the divergence reporter can afterwards
 *       distinguish a <i>mod's</i> registration from this module's own.</li>
 *   <li><b>Report the divergences that are unconditional or first-use</b> - see
 *       {@link TransferDivergences}, which also carries the full reason for each.</li>
 *   <li><b>Print the ledger at JVM exit</b>, so the divergences are visible in every captured log
 *       rather than only when someone remembers to look.</li>
 * </ol>
 */
public final class NativeBootstrap implements ModInitializer {

	private static volatile boolean installed;

	public NativeBootstrap() {
		// Fabric instantiates entrypoint classes reflectively through their no-arg constructor.
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Wire this module to the host. Idempotent. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		System.out.println("[Forbric] fabric-transfer-api-v1 native: installing; classLoader="
				+ describeClassLoader());

		// 1. this module's own registrations, before anything can be mistaken for a mod's.
		forceOwnRegistration();

		// 2. the divergences that hold from this moment on.
		TransferDivergences.arm();
		TransferDivergences.hostItemMovement();

		System.out.println("[Forbric] fabric-transfer-api-v1 native: item and fluid sided storage"
				+ " lookups registered (ItemStorage.SIDED/ITEM, FluidStorage.SIDED/ITEM);"
				+ " transaction manager is this module's own, see"
				+ " net.fabricmc.fabric.impl.transfer.transaction.TransactionManagerImpl");
		System.out.println("[Forbric] fabric-transfer-api-v1 native: declared divergences="
				+ TransferDivergences.declared());

		installed = true;
		System.out.println("[Forbric] fabric-transfer-api-v1 native: installed");
	}

	/**
	 * Touch the classes whose static initialisers perform this module's default registrations, so
	 * they run here and now rather than at some later, unrecorded moment.
	 */
	private static void forceOwnRegistration() {
		// A getstatic on a public static final field of a reference type does NOT force the
		// declaring class to initialise, so these are real dereferences, not class literals.
		System.out.println("[Forbric] fabric-transfer-api-v1 native: ItemStorage.ITEM=" + ItemStorage.ITEM);
		System.out.println("[Forbric] fabric-transfer-api-v1 native: ItemStorage.SIDED=" + ItemStorage.SIDED);
		System.out.println("[Forbric] fabric-transfer-api-v1 native: FluidStorage.ITEM=" + FluidStorage.ITEM);
		System.out.println("[Forbric] fabric-transfer-api-v1 native: FluidStorage.SIDED=" + FluidStorage.SIDED);
		System.out.println("[Forbric] fabric-transfer-api-v1 native: FluidVariantAttributes water name=\""
				+ FluidVariantAttributes.getName(net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant.of(net.minecraft.world.level.material.Fluids.WATER))
				+ "\"");
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}

	/** Divergence names this module declares, whether or not they have fired. For the acceptance mod. */
	public static java.util.List<String> declaredDivergences() {
		return TransferDivergences.declared();
	}

	/** Divergence names reported so far in this run. For the acceptance mod. */
	public static java.util.List<String> reportedDivergences() {
		return TransferDivergences.reported();
	}

	static {
		// The ledger must survive however the process ends: the harness kills the server, and Ctrl-C
		// is the normal way a developer stops one, so neither may be the moment the record is lost.
		Runtime.getRuntime().addShutdownHook(new Thread(TransferDivergences::printOnShutdown,
				"forbric-native-transfer-ledger"));
	}
}
