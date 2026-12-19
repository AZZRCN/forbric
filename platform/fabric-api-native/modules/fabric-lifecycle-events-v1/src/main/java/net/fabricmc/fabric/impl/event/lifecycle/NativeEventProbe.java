package net.fabricmc.fabric.impl.event.lifecycle;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.CommonLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.UnwiredEvent;

/**
 * The module's own answer to the question §7.1.14 of the lifecycle map raises:
 * <b>"did the hook actually fire?"</b>
 *
 * <h2>Why a green start is not evidence</h2>
 * The repo measured a case where a Mixin injector resolved cleanly, injected cleanly, and landed
 * on a method with zero callers — the game started, nothing was logged, and one hook was dead
 * ({@code JE26.2-lifecycle-interface-map.md} §7.1.14, {@code LevelExtractor.extractVisibleBlockEntities}).
 * "It started" therefore proves nothing about whether an event fires.
 *
 * <p>Fabric's native equivalent of that failure is: the module registers a NeoForge listener for
 * a Fabric event, the listener is accepted, and the NeoForge event never arrives. This counter is
 * what turns that into a fact.
 *
 * <h2>What it counts, and how</h2>
 * Every Fabric event this module wires has an entry here, created at install time. Each NeoForge
 * listener increments its entry <b>before</b> dispatching to Fabric listeners, so a count of
 * {@code 0} means "the host never fired the event", not "nobody was listening".
 *
 * <p>Two of those entries are not incremented by a NeoForge listener: {@code
 * ServerLifecycleEvents.START_DATA_PACK_RELOAD} and {@code END_DATA_PACK_RELOAD} are dispatched from
 * {@code MinecraftServerMixin}, because the host has the method and no event around it. The mixin
 * calls {@link #sourceFired(String)} at the same place, before the dispatch, and
 * {@link #assertArmed()} checks at install time that the mixin which is supposed to carry those
 * dispatches is shipped, listed in the mixin config, and still contains them.
 *
 * <p>An event that never fires during a run is reported at JVM exit with the reason it is
 * expected never to fire (most of them legitimately may not, in a short run). An event that
 * <b>should</b> have fired and did not is a defect and is reported as loudly.
 *
 * <h2>Why the counts are printed even when everything is fine</h2>
 * Because "the server started, therefore the lifecycle module works" is exactly the reasoning
 * this file exists to refute. The counts are the evidence; they are printed unconditionally so
 * they end up in every captured log without anyone having to remember a flag.
 */
public final class NativeEventProbe {

	/** How many times each wired Fabric event has been dispatched to its listeners. */
	private static final Map<String, AtomicLong> DISPATCHES = Collections.synchronizedMap(new LinkedHashMap<>());

	/** How many times each wired Fabric event's NeoForge source fired, including zero-listener fires. */
	private static final Map<String, AtomicLong> SOURCE_FIRES = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Events that are wired to a NeoForge source and are therefore expected to be able to fire. */
	private static final Set<String> WIRED = Collections.synchronizedSet(new LinkedHashSet<>());

	/** Events the module deliberately did not wire, with the reason, so the report is complete. */
	private static final Map<String, String> UNWIRED = Collections.synchronizedMap(new LinkedHashMap<>());

	/** How many dispatches of a high-frequency event are printed individually. */
	private static final long TRACE_LIMIT = 8L;

	/** Only counts, not dispatches, are printed after this many. */
	private static final long TRACE_EVERY = 200L;

	private static volatile boolean installed;

	private NativeEventProbe() {
	}

	/**
	 * Declare an event as wired to a host source.
	 *
	 * @param name fully qualified Fabric constant name, e.g.
	 *             {@code ServerTickEvents.START_SERVER_TICK}
	 */
	static void declareWired(String name) {
		WIRED.add(name);
		counter(DISPATCHES, name);
		counter(SOURCE_FIRES, name);
	}

	/** Declare an event as deliberately unwired, with the concrete reason. */
	static void declareUnwired(String name, String reason) {
		UNWIRED.put(name, reason);
	}

	static boolean isInstalled() {
		return installed;
	}

	static void markInstalled() {
		installed = true;
	}

	/**
	 * Record that the host fired the source event, regardless of whether any Fabric listener is
	 * registered.
	 *
	 * @return the number of source fires after this one, so callers can rate-limit their own
	 *         trace output without keeping their own counter
	 */
	public static long sourceFired(String name) {
		return counter(SOURCE_FIRES, name).incrementAndGet();
	}

	/** Record that a dispatch happened, and print it while the event is still novel or rare. */
	static void dispatched(String name) {
		long n = counter(DISPATCHES, name).incrementAndGet();

		if (n <= TRACE_LIMIT || n % TRACE_EVERY == 0L) {
			System.out.println("[Forbric] NATIVE-EVENT dispatch " + name + " #" + n
					+ " thread=" + Thread.currentThread().getName());
		}
	}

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

	/** True if every wired, non-silent event fired at least once. Used by the acceptance harness. */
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

	/** The full picture, for a log. */
	public static String report() {
		StringBuilder out = new StringBuilder();
		out.append("[Forbric] NATIVE-EVENT-LEDGER fabric-lifecycle-events-v1\n");
		out.append("[Forbric]   wired=").append(WIRED.size())
				.append(" unwired=").append(UNWIRED.size()).append('\n');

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

	/**
	 * Print the ledger. Called from a JVM shutdown hook so it appears in every run's log without a
	 * flag, including runs that end by {@code Ctrl-C} or by the harness killing the process.
	 */
	static void printOnShutdown() {
		System.out.println(report());
		System.out.flush();
	}

	/**
	 * Fails loudly if the module's own claims about itself are no longer true: the wired/unwired
	 * ledger must not contradict itself, and every event this module says is dispatched from a mixin
	 * must have a mixin that is shipped, listed in the shipped config, and still contains the
	 * dispatch.
	 *
	 * <p>This is a guard, not a feature: it exists so that a future edit which "fixes" an unwired
	 * event by handing out a normal one — the exact silent failure this module is built to refuse —
	 * cannot pass unnoticed, and so that the two mixin-dispatched events cannot degrade into
	 * "declared wired, nothing left to fire them". It is checked at install time against the
	 * declared lists and against the module's own class files and config.
	 *
	 * <h2>Why the mixin half exists, and how each check can fail</h2>
	 * {@code START_DATA_PACK_RELOAD} and {@code END_DATA_PACK_RELOAD} are not dispatched from
	 * {@link NativeEventBindings} and cannot be: NeoForge 26.2.0.88 posts no event at the head or
	 * the completion of {@code MinecraftServer.reloadResources}. They are dispatched from
	 * {@code net.fabricmc.fabric.mixin.event.lifecycle.MinecraftServerMixin}, which is the one
	 * shipped mixin. A wired name with no dispatch behind it is precisely the failure mode this
	 * module refuses to ship, so the wiring is checked rather than asserted:
	 * <ol>
	 *   <li>{@code LC-MIXIN-CONFIG} — {@code fabric-lifecycle-events-v1.mixins.json} must be
	 *       readable from the module jar, must contain {@code "required": true} and
	 *       {@code "defaultRequire": 1}, and must list the mixin by simple name. Fails if the config
	 *       is dropped from the jar, if either flag is relaxed (a config or an injector Mixin cannot
	 *       apply is then skipped silently and the startup stays green while the two events are
	 *       dead), or if the class is removed from the list.</li>
	 *   <li>{@code LC-MIXIN-CLASS} — the mixin class file must be in the jar. Fails if the class is
	 *       deleted or renamed without the config following.</li>
	 *   <li>{@code LC-MIXIN-DISPATCH} — the mixin's own bytecode must contain both the event's field
	 *       name and the listener interface method it invokes ({@code startDataPackReload} /
	 *       {@code endDataPackReload}). Fails if the {@code invoker()} dispatch statement is deleted
	 *       or retargeted at a different event, because the interface method name then disappears
	 *       from the constant pool. It deliberately does NOT accept the probe's string literal as
	 *       evidence: that literal carries the dotted event name, and the interface method name it
	 *       is paired with cannot survive the removal of the dispatch.</li>
	 *   <li>{@code LC-LEDGER-PARTITION} — every name in the mixin-dispatch table must be declared
	 *       wired and must not also be declared unwired. Fails if one of the two is quietly moved
	 *       back to the refused list while its mixin stays.</li>
	 *   <li>{@code LC-WIRED-NOT-REFUSED} — neither constant may be an {@link UnwiredEvent}. Fails if
	 *       someone reverts the constant to the refusal while the ledger says wired.</li>
	 * </ol>
	 *
	 * <p>What it does NOT check: that Mixin actually applied the config to a running game. That is
	 * not observable from a class loader, and it is covered by the anchor being {@code required:true}
	 * with {@code defaultRequire = 1} — a missing anchor stops the startup — plus the
	 * {@code sourceFires} counter in this ledger once a reload has happened.
	 *
	 * @throws IllegalStateException with every failure named, one per line
	 */
	static void assertArmed() {
		List<String> failures = new ArrayList<>();

		for (String name : WIRED) {
			if (UNWIRED.containsKey(name)) {
				failures.add("LC-LEDGER-PARTITION: event " + name + " is declared both wired and"
						+ " unwired; the ledger contradicts itself, refusing to install");
			}
		}

		checkMixinDispatch(failures);

		if (!failures.isEmpty()) {
			StringBuilder out = new StringBuilder("FORBRIC-LIFECYCLE-GUARD-FAILED checks=" + failures.size());

			for (String failure : failures) {
				out.append("\n  ").append(failure);
			}

			throw new IllegalStateException(out.toString());
		}
	}

	/**
	 * The wired events this module dispatches from a mixin instead of from
	 * {@link NativeEventBindings}, the mixin that must carry each one, and the listener interface
	 * method the dispatch invokes. The interface method name is what the bytecode check looks for
	 * besides the event's field name; see {@link #assertArmed()}.
	 */
	private static final Map<String, String[]> MIXIN_DISPATCHED = Map.of(
			"ServerLifecycleEvents.START_DATA_PACK_RELOAD",
			new String[] {"net.fabricmc.fabric.mixin.event.lifecycle.MinecraftServerMixin", "startDataPackReload"},
			"ServerLifecycleEvents.END_DATA_PACK_RELOAD",
			new String[] {"net.fabricmc.fabric.mixin.event.lifecycle.MinecraftServerMixin", "endDataPackReload"});

	/** The one mixin config this module ships. */
	private static final String MIXIN_CONFIG = "fabric-lifecycle-events-v1.mixins.json";

	private static void checkMixinDispatch(List<String> failures) {
		String config = readOwnResource(MIXIN_CONFIG);

		if (config == null) {
			failures.add("LC-MIXIN-CONFIG: cannot read " + MIXIN_CONFIG + " from the module jar."
					+ " Every event this module declares wired must have something that dispatches it,"
					+ " and for the two data-pack reload events that something is this config plus"
					+ " MinecraftServerMixin. With the config gone the module would still install and"
					+ " both events would be permanently silent.");
			return;
		}

		if (!config.matches("(?s).*\"required\"\\s*:\\s*true.*")) {
			failures.add("LC-MIXIN-CONFIG: " + MIXIN_CONFIG + " does not declare \"required\": true."
					+ " A config Mixin cannot apply is then skipped instead of failing, so a host"
					+ " upgrade that renames reloadResources would leave START/END_DATA_PACK_RELOAD"
					+ " declared wired and permanently dead, with a green startup.");
		}

		if (!config.matches("(?s).*\"defaultRequire\"\\s*:\\s*1.*")) {
			failures.add("LC-MIXIN-CONFIG: " + MIXIN_CONFIG + " does not declare"
					+ " \"defaultRequire\": 1. Under 0 an injector whose @At anchor has gone is skipped"
					+ " instead of throwing, and the module would install with the two reload events"
					+ " wired and one or both of them never dispatching.");
		}

		for (Map.Entry<String, String[]> entry : MIXIN_DISPATCHED.entrySet()) {
			String name = entry.getKey();
			String mixin = entry.getValue()[0];
			String interfaceMethod = entry.getValue()[1];

			if (!WIRED.contains(name)) {
				failures.add("LC-LEDGER-PARTITION: " + name + " is dispatched from " + mixin
						+ ", but the ledger does not declare it wired");
			}

			String simpleName = mixin.substring(mixin.lastIndexOf('.') + 1);

			if (!config.contains("\"" + simpleName + "\"")) {
				failures.add("LC-MIXIN-CONFIG: " + name + " is declared wired but " + MIXIN_CONFIG
						+ " does not list \"" + simpleName + "\", so nothing applies the dispatch");
			}

			byte[] mixinBytes = readResource(mixin.replace('.', '/') + ".class");

			if (mixinBytes == null) {
				failures.add("LC-MIXIN-CLASS: " + name + " is declared wired but the class file for "
						+ mixin + " is not in the module jar, so the dispatch does not exist");
				continue;
			}

			String mixinText = new String(mixinBytes, StandardCharsets.ISO_8859_1);
			String field = name.substring(name.indexOf('.') + 1);

			if (!mixinText.contains(field)) {
				failures.add("LC-MIXIN-DISPATCH: " + mixin + ".class does not reference "
						+ name + " at all; its constant pool has no \"" + field + "\". The dispatch"
						+ " statement is gone from the mixin source.");
			}

			if (!mixinText.contains(interfaceMethod)) {
				failures.add("LC-MIXIN-DISPATCH: " + mixin + ".class does not reference the listener"
						+ " interface method \"" + interfaceMethod + "\", so it no longer invokes the"
						+ " event's own listener type even if it mentions the constant. This check"
						+ " exists because the probe's string literal (which it does still contain)"
						+ " names the event without dispatching it.");
			}

			Event<?> event = mixinDispatchedEvent(name);

			if (event == null) {
				failures.add("LC-WIRED-NOT-REFUSED: " + name + " could not be read from its own"
						+ " declaration; the guard cannot confirm it is a real event");
			} else if (event instanceof UnwiredEvent) {
				failures.add("LC-WIRED-NOT-REFUSED: " + name + " is declared wired but is an"
						+ " UnwiredEvent, so registering a listener on it still throws while the"
						+ " ledger claims it is dispatched from " + mixin);
			}
		}
	}

	/** The two constants this module dispatches from its mixin, resolved without reflection. */
	private static Event<?> mixinDispatchedEvent(String name) {
		return switch (name) {
			case "ServerLifecycleEvents.START_DATA_PACK_RELOAD" ->
					ServerLifecycleEvents.START_DATA_PACK_RELOAD;
			case "ServerLifecycleEvents.END_DATA_PACK_RELOAD" -> ServerLifecycleEvents.END_DATA_PACK_RELOAD;
			default -> null;
		};
	}

	/** One of this module's own resources as UTF-8 text, or null when it is not in the jar. */
	private static String readOwnResource(String name) {
		try (InputStream in = NativeEventProbe.class.getClassLoader().getResourceAsStream(name)) {
			if (in == null) {
				return null;
			}

			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			return null;
		}
	}

	/** One of this module's own class files, or null when it is not in the jar. */
	private static byte[] readResource(String path) {
		try (InputStream in = NativeEventProbe.class.getClassLoader().getResourceAsStream(path)) {
			return in == null ? null : in.readAllBytes();
		} catch (IOException e) {
			return null;
		}
	}

	static {
		// Declared here rather than in install() so the ledger names every event even when the
		// module is loaded but install() has not run yet (which is itself a reportable state).
		declareWired("CommonLifecycleEvents.TAGS_LOADED");
		declareWired("ServerLifecycleEvents.SERVER_STARTING");
		declareWired("ServerLifecycleEvents.SERVER_STARTED");
		declareWired("ServerLifecycleEvents.SERVER_STOPPING");
		declareWired("ServerLifecycleEvents.SERVER_STOPPED");
		declareWired("ServerLifecycleEvents.SYNC_DATA_PACK_CONTENTS");
		// Dispatched from MinecraftServerMixin, not from NativeEventBindings: the host has the
		// method (MinecraftServer.reloadResources) and no event around it. See assertArmed().
		declareWired("ServerLifecycleEvents.START_DATA_PACK_RELOAD");
		declareWired("ServerLifecycleEvents.END_DATA_PACK_RELOAD");
		declareWired("ServerLevelEvents.LOAD");
		declareWired("ServerLevelEvents.UNLOAD");
		declareWired("ServerChunkEvents.CHUNK_LOAD");
		declareWired("ServerChunkEvents.CHUNK_GENERATE");
		declareWired("ServerChunkEvents.CHUNK_UNLOAD");
		declareWired("ServerTickEvents.START_SERVER_TICK");
		declareWired("ServerTickEvents.END_SERVER_TICK");
		declareWired("ServerTickEvents.START_LEVEL_TICK");
		declareWired("ServerTickEvents.END_LEVEL_TICK");
		declareWired("ServerEntityEvents.ENTITY_LOAD");
		declareWired("ServerEntityEvents.ALLOW_LOAD");
		declareWired("ServerEntityEvents.ENTITY_UNLOAD");
		declareWired("ServerEntityEvents.EQUIPMENT_CHANGE");

		declareUnwired("ServerLifecycleEvents.BEFORE_SAVE",
				"no NeoForge event at MinecraftServer.saveAllChunks HEAD");
		declareUnwired("ServerLifecycleEvents.AFTER_SAVE",
				"no NeoForge event at MinecraftServer.saveAllChunks TAIL");
		declareUnwired("ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE",
				"no NeoForge event carrying a chunk and a FullChunkStatus pair");
		declareUnwired("ServerBlockEntityEvents.BLOCK_ENTITY_LOAD",
				"NeoForge has no block-entity load event");
		declareUnwired("ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD",
				"NeoForge has no block-entity unload event");
	}

	static {
		// The ledger must survive however the process ends. A shutdown hook rather than a
		// "call me at the end" API: the harness kills the server, and Ctrl-C is the normal way a
		// developer stops one.
		Runtime.getRuntime().addShutdownHook(new Thread(NativeEventProbe::printOnShutdown,
				"forbric-native-event-ledger"));
	}
}
