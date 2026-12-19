package net.fabricmc.fabric.impl.event.interaction;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.fabric.api.event.client.player.ClientHotbarScrollEvents;
import net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.client.player.ClientPreAttackCallback;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.BlockEvents;
import net.fabricmc.fabric.api.event.player.ItemEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.PlayerPickItemEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;

/**
 * The module's own answer to the question the lifecycle map raises in its section 7.1.14:
 * <b>"did the hook actually fire?"</b>
 *
 * <h2>Why "the mod loaded" is not evidence</h2>
 * The repo has already measured a case where an injector resolved cleanly, applied cleanly, and
 * landed on a method with no callers: the game started, nothing was logged, and one hook was dead.
 * A NeoForge-native module has the same failure available in a different form: the listener is
 * registered for a host event that the host never posts. A counter is what turns that from a
 * suspicion into a fact.
 *
 * <p>Every Fabric event this module wires has an entry here, created when the class initialises.
 * Each host listener increments its entry <b>before</b> dispatching, so {@code 0} means "the host
 * never fired the source", not "nobody was listening".
 *
 * <p>Every event the module refuses is also named here, with its reason, so the ledger is complete
 * in both directions and a reader can see the denominator.
 */
public final class NativeEventProbe {

	/** Dispatches to Fabric listeners per wired event. */
	private static final Map<String, AtomicLong> DISPATCHES = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Host-side source fires per wired event, including fires with zero Fabric listeners. */
	private static final Map<String, AtomicLong> SOURCE_FIRES = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Events wired to a host source. */
	private static final Set<String> WIRED = Collections.synchronizedSet(new LinkedHashSet<>());

	/** Events deliberately not wired, with the concrete reason. */
	private static final Map<String, String> UNWIRED = Collections.synchronizedMap(new LinkedHashMap<>());

	/** How many dispatches of a high-frequency event are printed individually. */
	private static final long TRACE_LIMIT = 8L;

	/** Only counts, not dispatches, are printed after this many. */
	private static final long TRACE_EVERY = 200L;

	private static volatile boolean installed;

	private NativeEventProbe() {
	}

	/** Declare an event as wired to a host source. */
	public static void declareWired(String name) {
		WIRED.add(name);
		counter(DISPATCHES, name);
		counter(SOURCE_FIRES, name);
	}

	/** Declare an event as deliberately unwired, with the concrete reason. */
	public static void declareUnwired(String name, String reason) {
		UNWIRED.put(name, reason);
	}

	public static boolean isInstalled() {
		return installed;
	}

	static void markInstalled() {
		installed = true;
	}

	/**
	 * Record that the host fired the source event, before dispatching.
	 *
	 * @return how many times the source has now fired, so callers can rate-limit their own traces
	 */
	public static long sourceFired(String name) {
		return counter(SOURCE_FIRES, name).incrementAndGet();
	}

	/** Record a dispatch, printing the first few and then every two hundredth. */
	static void dispatched(String name) {
		long n = counter(DISPATCHES, name).incrementAndGet();

		if (n <= TRACE_LIMIT || n % TRACE_EVERY == 0L) {
			System.out.println("[Forbric] NATIVE-EVENT dispatch " + name + " #" + n
					+ " thread=" + Thread.currentThread().getName());
		}
	}

	/**
	 * Report a divergence once, the first time its event fires.
	 *
	 * <p>Once per event per JVM, not once per fire: a divergence on a per-tick event must not drown
	 * the log, and a divergence on a rare event must not be missable.
	 */
	static void reportOnce(String name, String detail) {
		if (REPORTED.add(name)) {
			System.out.println("[Forbric] NATIVE-EVENT-DIVERGENCE " + name + ": " + detail);
		}
	}

	private static final Set<String> REPORTED = Collections.synchronizedSet(new LinkedHashSet<>());

	private static AtomicLong counter(Map<String, AtomicLong> map, String name) {
		synchronized (map) {
			AtomicLong existing = map.get(name);

			if (existing == null) {
				existing = new AtomicLong();
				map.put(name, existing);
			}

			return existing;
		}
	}

	/** Every wired event that has never seen its host source fire. */
	public static List<String> neverFired() {
		List<String> never = new ArrayList<>();

		synchronized (SOURCE_FIRES) {
			for (Map.Entry<String, AtomicLong> entry : SOURCE_FIRES.entrySet()) {
				if (entry.getValue().get() == 0L) {
					never.add(entry.getKey());
				}
			}
		}

		return never;
	}

	/** The full picture, for a log or for the acceptance harness. */
	public static String report() {
		StringBuilder out = new StringBuilder();

		out.append("[Forbric] NATIVE-EVENT-LEDGER fabric-events-interaction-v0\n");
		out.append("[Forbric]   wired=").append(WIRED.size())
				.append(" unwired=").append(UNWIRED.size())
				.append(" installed=").append(installed).append('\n');

		synchronized (SOURCE_FIRES) {
			for (Map.Entry<String, AtomicLong> entry : SOURCE_FIRES.entrySet()) {
				String name = entry.getKey();
				long source = entry.getValue().get();
				long dispatched = DISPATCHES.get(name) == null ? 0L : DISPATCHES.get(name).get();

				out.append("[Forbric]   ").append(source == 0L ? "NEVER-FIRED " : "fired       ")
						.append(name).append(" sourceFires=").append(source)
						.append(" dispatches=").append(dispatched).append('\n');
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
	 * Fails loudly if an event is declared both wired and unwired.
	 *
	 * <p>A guard, not a feature: it exists so that a future edit which "fixes" a refused event by
	 * handing out a normal one — the exact silent failure this module refuses — cannot pass
	 * unnoticed.
	 */
	static void assertLedgerConsistent() {
		for (String name : WIRED) {
			if (UNWIRED.containsKey(name)) {
				throw new IllegalStateException("[Forbric] event " + name
						+ " is declared both wired and unwired; the ledger contradicts itself, refusing to install");
			}
		}
	}

	static {
		declareWired("AttackBlockCallback.EVENT");
		declareWired("AttackEntityCallback.EVENT");
		declareWired("BlockEvents.USE_ITEM_ON");
		declareWired("ItemEvents.USE_ON");
		declareWired("ItemEvents.USE");
		declareWired("PlayerBlockBreakEvents.BEFORE");
		declareWired("PlayerBlockBreakEvents.CANCELED");
		declareWired("UseBlockCallback.EVENT");
		declareWired("UseEntityCallback.EVENT");
		declareWired("UseItemCallback.EVENT");
		declareWired("ClientPlayerBlockBreakEvents.AFTER");
		declareWired("ClientHotbarScrollEvents.ALLOW");
		declareWired("ClientHotbarScrollEvents.BEFORE");
		declareWired("ClientHotbarScrollEvents.AFTER");
	}

	static {
		// The refusals, taken from the constants themselves so the ledger cannot drift from what a
		// mod actually receives when it registers.
		declareUnwired("PlayerBlockBreakEvents.AFTER", reasonOf(PlayerBlockBreakEvents.AFTER));
		declareUnwired("PlayerPickItemEvents.BLOCK", reasonOf(PlayerPickItemEvents.BLOCK));
		declareUnwired("PlayerPickItemEvents.ENTITY", reasonOf(PlayerPickItemEvents.ENTITY));
		declareWired("ClientPreAttackCallback.EVENT");
		declareUnwired("BlockEvents.USE_WITHOUT_ITEM", reasonOf(BlockEvents.USE_WITHOUT_ITEM));
	}

	/** The refusal reason carried by an unwired event, or a description if it is not one. */
	private static String reasonOf(Object event) {
		if (event instanceof net.fabricmc.fabric.api.event.player.InteractionUnwiredEvent<?> unwired) {
			return unwired.reason();
		}

		if (event instanceof net.fabricmc.fabric.api.event.client.player.ClientUnwiredEvent<?> unwired) {
			return unwired.reason();
		}

		return "refused, but the constant is not an unwired event: this ledger entry is stale";
	}

	static {
		// The ledger must survive however the process ends: the acceptance harness stops the server
		// and Ctrl-C is how a developer stops one. A shutdown hook covers both.
		Runtime.getRuntime().addShutdownHook(new Thread(NativeEventProbe::printOnShutdown,
				"forbric-native-event-ledger"));
	}
}
