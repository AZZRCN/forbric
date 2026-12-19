package net.fabricmc.fabric.impl.command;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The module's runtime account: how many times the bridge actually fired, what the guard measured,
 * and what the module refused.
 *
 * <p>Printed at JVM exit rather than on first fire, for the same reason the other modules do it:
 * "register a command and see it fail" is a claim about a listener that never ran, and a harness
 * that only looks at the start of a log cannot tell that apart from a module that was never
 * installed.
 *
 * <p>Nothing here names a client-only class. The ledger is printed on a dedicated server as well,
 * and a shutdown hook that needlessly loads {@code ClientCommandSourceStack} would turn a report
 * into a failure.
 */
public final class NativeCommandProbe {
	private static final AtomicInteger BRIDGE_FIRINGS = new AtomicInteger();
	private static volatile boolean installed;
	private static volatile String guardSummary = "(guard did not run)";
	private static volatile String clientSummary = "(client entrypoint did not run on this JVM)";

	private NativeCommandProbe() {
	}

	static void markBridgeFired() {
		BRIDGE_FIRINGS.incrementAndGet();
	}

	static int bridgeFirings() {
		return BRIDGE_FIRINGS.get();
	}

	static void markInstalled(String summary) {
		guardSummary = summary;

		if (installed) {
			return;
		}
		installed = true;
		Runtime.getRuntime().addShutdownHook(new Thread(NativeCommandProbe::printLedger,
				"forbric-command-api-v2-ledger"));
	}

	public static void markClientInstalled(String summary) {
		clientSummary = summary;
	}

	private static void printLedger() {
		System.out.println("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-command-api-v2:"
				+ " server-bridge-firings=" + BRIDGE_FIRINGS.get()
				+ " server-guard=" + guardSummary
				+ " client=" + clientSummary
				+ " declared-divergences=[" + NativeCommandDivergences.CALLBACK_INSIDE_HOST_EVENT
				+ ", " + NativeCommandDivergences.CLIENT_CALLBACK_PER_TREE_REBUILD
				+ ", " + NativeCommandDivergences.CLIENT_SOURCE_TYPE
				+ ", " + NativeCommandDivergences.REFRESH_REPOSTS_REGISTRATION_EVENT
				+ ", " + NativeCommandDivergences.ARGUMENT_TYPE_REGISTRY_WRITE_THROWS + "]"
				+ " refused=[]");
	}
}
