package net.fabricmc.fabric.impl.networking;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * This module's ledger: which Fabric networking surface is wired, which is refused, and how many
 * times each wired source actually fired.
 *
 * <p>The same instrument, and the same reason, as {@code NativeEventProbe} in
 * {@code fabric-events-interaction-v0}: "the mod loaded" is not evidence that a hook is alive. A
 * counter that stays at zero is what turns "the host never fired this" from a suspicion into a
 * fact, and the refusal list is what makes the denominator visible in both directions.
 */
public final class NetworkingProbe {

	/** Registrations/dispatches per wired name. */
	private static final Map<String, AtomicLong> COUNTS = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Wired names, in declaration order. */
	private static final Set<String> WIRED = Collections.synchronizedSet(new LinkedHashSet<>());

	/** Refused names with the concrete reason. */
	private static final Map<String, String> UNWIRED = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Divergences already announced, so each is printed once per JVM. */
	private static final Set<String> REPORTED = Collections.synchronizedSet(new LinkedHashSet<>());

	private static volatile boolean installed;

	private NetworkingProbe() {
	}

	public static void declareWired(String name) {
		WIRED.add(name);
		counter(name);
	}

	public static void declareUnwired(String name, String reason) {
		UNWIRED.put(name, reason);
	}

	public static boolean isInstalled() {
		return installed;
	}

	static void markInstalled() {
		installed = true;
	}

	/** Record one observation of a wired source and return the new total. */
	public static long fired(String name) {
		return counter(name).incrementAndGet();
	}

	/**
	 * Report a divergence once per JVM, the first time the thing it describes is observed.
	 *
	 * <p>Once, not once per occurrence: a divergence on a per-payload path must not drown the log,
	 * and a divergence on a rare path must not be missable.
	 */
	public static void reportOnce(String name, String detail) {
		if (REPORTED.add(name)) {
			System.out.println("[Forbric] NATIVE-EVENT-DIVERGENCE " + name + ": " + detail);
		}
	}

	/** A refusal reason as a mod would see it, or a marker that the ledger entry is stale. */
	public static String reasonOf(Object event) {
		if (event instanceof NetworkingUnwiredEvent<?> unwired) {
			return unwired.reason();
		}

		return "recorded as refused, but the constant is not an unwired event: this ledger entry is stale";
	}

	private static AtomicLong counter(String name) {
		synchronized (COUNTS) {
			return COUNTS.computeIfAbsent(name, k -> new AtomicLong());
		}
	}

	/** Wired names whose source has never been observed. */
	public static List<String> neverFired() {
		List<String> never = new ArrayList<>();

		synchronized (COUNTS) {
			for (Map.Entry<String, AtomicLong> entry : COUNTS.entrySet()) {
				if (entry.getValue().get() == 0L && WIRED.contains(entry.getKey())) {
					never.add(entry.getKey());
				}
			}
		}

		return never;
	}

	public static String report() {
		StringBuilder out = new StringBuilder();

		out.append("[Forbric] NATIVE-EVENT-LEDGER fabric-networking-api-v1\n");
		out.append("[Forbric]   wired=").append(WIRED.size())
				.append(" unwired=").append(UNWIRED.size())
				.append(" installed=").append(installed).append('\n');

		synchronized (COUNTS) {
			for (Map.Entry<String, AtomicLong> entry : COUNTS.entrySet()) {
				if (!WIRED.contains(entry.getKey())) {
					continue;
				}
				long n = entry.getValue().get();
				out.append("[Forbric]   ").append(n == 0L ? "NEVER-FIRED " : "fired       ")
						.append(entry.getKey()).append(" count=").append(n).append('\n');
			}
		}

		synchronized (UNWIRED) {
			for (Map.Entry<String, String> entry : UNWIRED.entrySet()) {
				out.append("[Forbric]   NOT-WIRED   ").append(entry.getKey())
						.append(" -- ").append(entry.getValue()).append('\n');
			}
		}

		return out.toString();
	}

	static void printOnShutdown() {
		System.out.println(report());
		System.out.flush();
	}

	/**
	 * Fails loudly if a name is declared both wired and refused.
	 *
	 * <p>A guard, not a feature: it exists so that an edit which "fixes" a refused event by handing
	 * out a normal one cannot pass unnoticed.
	 */
	public static void assertLedgerConsistent() {
		for (String name : WIRED) {
			if (UNWIRED.containsKey(name)) {
				throw new IllegalStateException("[Forbric] networking event " + name
						+ " is declared both wired and unwired; the ledger contradicts itself, refusing to install");
			}
		}
	}

	static {
		// The server-side wired declarations. As of 2026-10-26 this block declares NO refusal: every
		// published networking event is wired, the last one (ServerLoginConnectionEvents.DISCONNECT)
		// included. The refused-event mechanism above is kept so a future refusal has a place to be
		// declared (and the ledger prints unwired=0 as the explicit denominator) rather than being
		// added as a normal event that nothing calls.
		//
		// ONLY server-side classes are named here. The client-side ones live in
		// NetworkingClientProbe, which is loaded only when the client is present - see that class
		// for the measured reason, which is not a style preference.
		// ServerPlayConnectionEvents.INIT used to sit here as a refusal. It is wired as of 2026-10-25 from
		// ServerPlayListenerInit at the RETURN of the ServerGamePacketListenerImpl constructor (upstream's
		// own anchor, four-argument constructor, UntrackedPacketListener skipped as upstream skips it), so
		// the entry moved to the wired list below. The entry that used to be HERE would have made
		// assertLedgerConsistent() throw if both had been left: a name in both sets is the one thing the
		// ledger refuses to tolerate.

		// Wired 2026-10-26 with the login-query protocol. QUERY_START used to sit below as a refusal
		// whose reason named an unimplemented protocol; the protocol is now implemented
		// (ServerLoginQueryAddon.queryTick fires it, ServerLoginQueryTickMixin holds the login open
		// for it), so the entry is a wired one and the refusal is gone. A query answer that reached
		// a receiver is counted separately, because "the event fired" and "an answer was routed"
		// are different observations and a run needs both.
		declareWired("ServerLoginConnectionEvents.QUERY_START");
		declareWired("ServerLoginNetworking.query-answer");

		// Wired 2026-10-26 with the login-disconnect drive. DISCONNECT used to sit below as the
		// module's last server-side event refusal. Its anchor (ServerLoginListenerInit's onDisconnect
		// inject) already existed; what was missing was a drive that ends a login during the
		// handshake. platform/fabric-api-native/testmod's LoginDisconnectDrive now opens a real TCP
		// connection back to the dedicated server and drops it mid-login, and requires a completed
		// login in the same run NOT to fire it.
		declareWired("ServerLoginConnectionEvents.DISCONNECT");

		// The four Clientbound*ChannelEvents entries used to sit ABOVE this line as refusals, and they
		// were stale: the constants have been real events since 2026-10-24 (NetworkRegistryChannelEventsMixin
		// fires them from NetworkRegistry.onMinecraftRegister/onMinecraftUnregister, and the module manifest
		// records the measurement). reasonOf() said so on every run - "recorded as refused, but the constant
		// is not an unwired event: this ledger entry is stale" - which is the ledger admitting the
		// contradiction instead of hiding it. A ledger that prints four stale rows cannot be read as an
		// account of what is wired, so they are declared for what they are. No wiring changed here.
		declareWired("ClientboundPlayChannelEvents.REGISTER");
		declareWired("ClientboundPlayChannelEvents.UNREGISTER");
		declareWired("ClientboundConfigurationChannelEvents.REGISTER");
		declareWired("ClientboundConfigurationChannelEvents.UNREGISTER");

		// Wired 2026-10-24 from ServerConfigurationConnectionMixin. CORRECTED 2026-10-26, twice.
		// (1) The earlier text said this harness "never opens a configuration connection (no client
		// socket)"; the login-disconnect drive's completed-login control now DOES - it completes a
		// login and the server builds ServerConfigurationPacketListenerImpl. (2) More importantly, the
		// three hooks used to dispatch these events WITHOUT incrementing this probe, so the ledger
		// printed NEVER-FIRED for sources that may have fired; the counters were added at the same
		// time. On the e2e run BEFORE_CONFIGURE and DISCONNECT are now observed for that control
		// connection (the first configuration payload proves startConfiguration ran; the connection is
		// dropped during configuration), while CONFIGURE needs a client that answers the configuration
		// ping and that drive's peer does not. The constants are still NOT on the test mod's REQUIRED
		// list: the drive that opens the connection asserts the login DISCONNECT control, not these.
		declareWired("ServerConfigurationConnectionEvents.BEFORE_CONFIGURE");
		declareWired("ServerConfigurationConnectionEvents.CONFIGURE");
		declareWired("ServerConfigurationConnectionEvents.DISCONNECT");

		// Wired 2026-10-27 with ServerPlayNetworking.reconfigure. These are not event constants: they
		// are the two host steps a reconfiguration must reach for the flag to mean anything - the
		// request itself, and the client's acknowledgement that lets the configuration listener start
		// its phase (ServerPlayListenerInit at the RETURN of handleConfigurationAcknowledged). A
		// playerless dedicated-server run leaves both at NEVER-FIRED, which is the honest denominator:
		// no play connection exists there to reconfigure. The client harness's reconfigure drive is
		// what reaches them.
		declareWired("ServerPlayNetworking.reconfigure");
		declareWired("ServerPlayNetworking.reconfigure.acknowledged");

		// Wired 2026-10-25, entries 5 and 6 of the six-entry series. Both are method hooks into the
		// listener constructors this module now owns a mixin for (ServerLoginListenerInit and
		// ServerPlayListenerInit), so neither depends on a host event. They fire on the server's Netty I/O
		// thread as a connection is accepted and as its play handler is built, which is why a listener
		// there must not assume the server thread.
		declareWired("ServerLoginConnectionEvents.INIT");
		declareWired("ServerPlayConnectionEvents.INIT");
	}

	static {
		Runtime.getRuntime().addShutdownHook(new Thread(NetworkingProbe::printOnShutdown,
				"forbric-native-event-ledger"));
	}
}
