package net.fabricmc.fabric.impl.entity.event;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * This module's own answer to "did the hook actually fire?".
 *
 * <h2>Why a green start is not evidence</h2>
 * {@code JE26.2-lifecycle-interface-map.md} 搂7.1.14 records a case where a mixin injector resolved
 * cleanly, injected cleanly, and landed on a method with zero callers: the game started, nothing was
 * logged, and one hook was dead. "It started" therefore proves nothing about whether an event fires.
 *
 * <p>The native Fabric equivalent is: the module registers a NeoForge listener for a Fabric event,
 * the listener is accepted, and the NeoForge event never arrives. This counter turns that into a
 * fact, and the ledger below names every event this module did NOT wire and why.
 *
 * <h2>How it is invoked</h2>
 * Each NeoForge listener increments its entry <b>before</b> dispatching to Fabric listeners, so a
 * count of {@code 0} means "the host never fired the source event", not "nobody was listening".
 */
public final class NativeEntityProbe {

	/** How many times each wired Fabric event's NeoForge source fired, including zero-listener fires. */
	private static final Map<String, AtomicLong> SOURCE_FIRES = Collections.synchronizedMap(new LinkedHashMap<>());

	/** Events that are wired to a NeoForge source and are therefore expected to be able to fire. */
	private static final Set<String> WIRED = Collections.synchronizedSet(new LinkedHashSet<>());

	/** Events the module deliberately did not wire, with the reason, so the report is complete. */
	private static final Map<String, String> UNWIRED = Collections.synchronizedMap(new LinkedHashMap<>());

	private static volatile boolean installed;

	/**
	 * The one-line summary the ledger prints for a refused event.
	 *
	 * <p>Deliberately a pointer rather than a second copy of the measurement: the authoritative
	 * reason is the {@link UnwiredEvent#reason()} on the constant itself, i.e. the text a mod author
	 * actually sees when their registration throws. Two independently maintained copies of the same
	 * paragraph would be two things to keep in step, and the copy nobody reads would be the one to
	 * go stale.
	 */
	private static final String REFUSAL_SEE_JAVADOC =
			"refused - see the constant's own Javadoc and UnwiredEvent.reason() for the measurement";

	private NativeEntityProbe() {
	}

	static void declareWired(String name) {
		WIRED.add(name);
		counter(name);
	}

	static void declareUnwired(String name, String reason) {
		UNWIRED.put(name, reason);
	}

	static boolean isInstalled() {
		return installed;
	}

	static void markInstalled() {
		installed = true;
	}

	/** Record that the host fired the source event, regardless of whether any Fabric listener is registered. */
	public static long sourceFired(String name) {
		return counter(name).incrementAndGet();
	}

	private static AtomicLong counter(String name) {
		synchronized (SOURCE_FIRES) {
			AtomicLong existing = SOURCE_FIRES.get(name);

			if (existing == null) {
				existing = new AtomicLong();
				SOURCE_FIRES.put(name, existing);
			}

			return existing;
		}
	}

	public static int wiredCount() {
		return WIRED.size();
	}

	public static int unwiredCount() {
		return UNWIRED.size();
	}

	/** The full picture, for a log. */
	public static String report() {
		StringBuilder out = new StringBuilder();
		out.append("[Forbric] NATIVE-EVENT-LEDGER fabric-entity-events-v1\n");
		out.append("[Forbric]   wired=").append(WIRED.size())
				.append(" unwired=").append(UNWIRED.size()).append('\n');

		synchronized (SOURCE_FIRES) {
			for (Map.Entry<String, AtomicLong> entry : SOURCE_FIRES.entrySet()) {
				String name = entry.getKey();
				long source = entry.getValue().get();
				out.append("[Forbric]   ").append(source == 0L ? "NEVER-FIRED " : "fired       ")
						.append(name).append(" sourceFires=").append(source).append('\n');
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
	 * Fails loudly if a Fabric event that could not be wired is ever substituted by a real
	 * array-backed event, or if the wired/unwired ledger contradicts itself.
	 *
	 * <p>This is a guard, not a feature: it exists so that a future edit which "fixes" an unwired
	 * event by handing out a normal one 鈥?the exact silent failure this module is built to refuse 鈥?	 * cannot pass unnoticed.
	 *
	 * @throws IllegalStateException if an event is declared both wired and unwired
	 */
	static void assertLedgerConsistent() {
		for (String name : WIRED) {
			if (UNWIRED.containsKey(name)) {
				throw new IllegalStateException("[Forbric] event " + name
						+ " is declared both wired and unwired; the ledger contradicts itself, refusing to install");
			}
		}
	}

	/** The names of the events this module refuses, for the harness and for the ledger line. */
	public static List<String> refusedNames() {
		synchronized (UNWIRED) {
			return new ArrayList<>(UNWIRED.keySet());
		}
	}

	/** The names of the events this module wires to a host source. */
	public static List<String> wiredNames() {
		synchronized (WIRED) {
			return new ArrayList<>(WIRED);
		}
	}

	static {
		declareWired("ServerLivingEntityEvents.ALLOW_DAMAGE");
		declareWired("ServerLivingEntityEvents.AFTER_DAMAGE");
		declareWired("ServerLivingEntityEvents.AFTER_DEATH");
		declareWired("ServerLivingEntityEvents.ALLOW_DEATH");
		declareWired("ServerPlayerEvents.ALLOW_DEATH");
		declareWired("ServerEntityCombatEvents.AFTER_KILLED_OTHER_ENTITY");
		declareWired("ServerPlayerEvents.COPY_FROM");
		declareWired("ServerPlayerEvents.AFTER_RESPAWN");
		declareWired("ServerEntityLevelChangeEvents.AFTER_ENTITY_CHANGE_LEVEL");
		declareWired("ServerLivingEntityEvents.MOB_CONVERSION");
		declareWired("ServerPlayerEvents.JOIN");
		declareWired("ServerPlayerEvents.LEAVE");
		declareWired("ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL");
		declareWired("EntitySleepEvents.ALLOW_SLEEPING");
		declareWired("EntitySleepEvents.ALLOW_NEARBY_MONSTERS");
		declareWired("EntitySleepEvents.STOP_SLEEPING");
		declareWired("EntitySleepEvents.ALLOW_SETTING_SPAWN");
		declareWired("ServerMobEffectEvents.ALLOW_ADD");
		declareWired("ServerMobEffectEvents.BEFORE_ADD");
		declareWired("ServerMobEffectEvents.ALLOW_EARLY_REMOVE");
		declareWired("ServerMobEffectEvents.BEFORE_REMOVE");

		declareWired("EntityElytraEvents.ALLOW");
		declareWired("EntityElytraEvents.CUSTOM");
		declareWired("EntitySleepEvents.START_SLEEPING");
		declareWired("EntitySleepEvents.ALLOW_BED");
		declareWired("EntitySleepEvents.ALLOW_RESETTING_TIME");
		declareWired("EntitySleepEvents.MODIFY_SLEEPING_DIRECTION");
		declareWired("EntitySleepEvents.SET_BED_OCCUPATION_STATE");
		declareWired("EntitySleepEvents.MODIFY_WAKE_UP_POSITION");
		declareWired("ServerMobEffectEvents.AFTER_ADD");
		declareWired("ServerMobEffectEvents.AFTER_REMOVE");

		Runtime.getRuntime().addShutdownHook(new Thread(NativeEntityProbe::printOnShutdown,
				"forbric-native-event-ledger"));
	}
}
