package net.fabricmc.fabric.impl.entity.event;

import net.fabricmc.api.ModInitializer;

/**
 * The module's Fabric {@code main} entrypoint: the single point at which this module wires itself to
 * the host.
 *
 * <h2>Why an entrypoint and not a static initialiser or {@code @EventBusSubscriber}</h2>
 * <ul>
 *   <li>A {@code static {}} block runs on whichever thread first touches any class in the module, at
 *       whatever moment that happens. The module could then be half-wired while the first entity
 *       event is already being dispatched, and the resulting behaviour would depend on class-loading
 *       order — exactly the kind of thing that produces an intermittent "my listener never ran".</li>
 *   <li>{@code @EventBusSubscriber} delegates the choice to FML's annotation scan. If the scan does
 *       not find the class, registration silently does not happen and the only symptom is that events
 *       do not arrive.</li>
 *   <li>An entrypoint is driven by Forbric's own runtime at a known node (P09), the call is visible
 *       in the fusion trace, and {@link #install()} is idempotent.</li>
 * </ul>
 *
 * <h2>The order inside {@link #install()}, and why it is that order</h2>
 * <ol>
 *   <li>{@link NativeEntityGuard#assertArmed()} runs <b>first</b>, before a single listener is
 *       registered. It checks the things that are true or false independently of the game: that the
 *       published event constants partition into wired and refused, that every refusal actually
 *       throws by name, that the wiring statements are present in the shipped class, and — the one
 *       that needs the game's own class loading — that {@code MobEffect} really is a
 *       {@code FabricMobEffect} on the class the game is running. That last one is the check that
 *       answers the recorded warning that a class tweaker can be <i>logged as applied</i> while being
 *       <i>absent on the loaded class</i>: it is measured on the loaded class, not on the log.</li>
 *   <li>Only then is the wiring installed.</li>
 *   <li>The ledger is printed at JVM exit by {@link NativeEntityProbe}, including every event that
 *       never fired and every event that is not wired at all.</li>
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

	/**
	 * Wire this module to NeoForge. Idempotent, and loud on failure.
	 *
	 * @throws IllegalStateException if the module's guard fails, naming every check that failed
	 */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		// The guard first, deliberately: a module that wires itself and THEN discovers its own
		// ledger is inconsistent has already handed a mod a listener for an event it may never fire.
		NativeEntityGuard.assertArmed();
		NativeEntityProbe.assertLedgerConsistent();

		System.out.println("[Forbric] fabric-entity-events-v1 native: installing;"
				+ " classLoader=" + describeClassLoader()
				+ " wired=" + NativeEntityProbe.wiredCount()
				+ " refused=" + NativeEntityProbe.unwiredCount());

		NativeEntityBindings.installServer();

		// Printed at install time rather than on first fire, because it can NEVER fire: see the
		// reason. This is a divergence in an ARGUMENT rather than in a firing point, and the module's
		// declarative ledger cannot carry it (divergences-reported-at-runtime resolves entries as
		// public static FIELDS of events), so it is stated here where every captured log will have it.
		System.out.println("[Forbric] NATIVE-EVENT-DIVERGENCE ServerMobEffectEvents.EffectEventContext:"
				+ " EffectEventContext.isFromCommand() is ALWAYS false and commandName() is ALWAYS null on"
				+ " Forbric. Upstream fills them from two @WrapMethod injectors - one on"
				+ " CommandQueueEntry.execute, one on ContextChain.runExecutable - which push an"
				+ " EffectEventContextImpl onto MobEffectUtil's thread-local stack. This module ships no"
				+ " mixin, and NeoForge posts no command-execution event carrying the command node, so the"
				+ " context cannot be established. A mod that branches on ctx.isFromCommand() takes the"
				+ " non-command path; the three ServerMobEffectEvents callbacks themselves still fire.");

		installed = true;
		NativeEntityProbe.markInstalled();

		System.out.println("[Forbric] FORBRIC-ENTITY-GUARD PASSED"
				+ " bridge=mob-effect-classtweaker-applied-on-loaded-class"
				+ " wired=" + NativeEntityProbe.wiredCount()
				+ " refused=" + NativeEntityProbe.unwiredCount());
		System.out.println("[Forbric] fabric-entity-events-v1 native: installed");
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}
}
