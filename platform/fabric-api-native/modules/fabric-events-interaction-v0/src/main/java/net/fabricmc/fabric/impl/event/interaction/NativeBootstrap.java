package net.fabricmc.fabric.impl.event.interaction;

import net.fabricmc.api.ModInitializer;

/**
 * The module's Fabric {@code main} entrypoint: the single point at which this module wires itself
 * to the host.
 *
 * <h2>Why an entrypoint, and not a static initialiser or {@code @EventBusSubscriber}</h2>
 * <ul>
 *   <li>A {@code static {}} block runs on whichever thread first touches a class in the module, at
 *       whatever moment that happens; the module could be half-wired when the first interaction
 *       event arrives.</li>
 *   <li>{@code @EventBusSubscriber} delegates the choice to FML's annotation scan. If the scan
 *       misses the class, registration silently does not happen and the only symptom is that
 *       events never arrive.</li>
 *   <li>An entrypoint is driven by Forbric's own runtime at a known node, the call appears in the
 *       fusion trace, and {@link #install()} is idempotent.</li>
 * </ul>
 *
 * <h2>Side split</h2>
 * {@link ClientBindings} is referenced only from {@link #installClient()}, which is called only
 * when {@code net.minecraft.client.Minecraft} is resolvable. On a dedicated server that class is
 * absent and the JVM never has to resolve {@code ClientBindings}, because the reference sits
 * inside a conditional <b>method call</b> rather than in a shared method body. A mod jar that
 * references client-only classes is normal on both platforms; the difference is that this module
 * never loads them on the wrong side.
 *
 * <p>This module's client half is compiled and ledgered but has <b>not</b> been run on a live
 * client by this project's acceptance harness, which starts a dedicated server. That is stated in
 * the module's evidence report rather than implied.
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
	 * @throws IllegalStateException if the module's own event ledger is inconsistent
	 */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		NativeEventProbe.assertLedgerConsistent();

		System.out.println("[Forbric] fabric-events-interaction-v0 native: installing;"
				+ " classLoader=" + describeClassLoader());

		// The router first: it is upstream's own entrypoint, and its AttackBlockCallback listener
		// must be registered before any other mod's, exactly as it is on Fabric where the module's
		// entrypoint is driven before the mods that depend on it.
		InteractionEventsRouter.install();

		NativeEventBindings.installServer();

		if (isClientPresent()) {
			installClient();
		} else {
			System.out.println("[Forbric] fabric-events-interaction-v0 native: dedicated server side,"
					+ " client bindings not installed (net.minecraft.client.Minecraft is absent)");
		}

		installed = true;
		NativeEventProbe.markInstalled();

		System.out.println("[Forbric] fabric-events-interaction-v0 native: installed");
	}

	/**
	 * Wire the client-side events.
	 *
	 * <p>Separated into its own method so the {@code ClientBindings} reference is only resolved
	 * when this method is actually called. That is the difference between "the class is in the jar"
	 * (harmless) and "the class was loaded on a dedicated server" (a {@code NoClassDefFoundError}
	 * whose stack trace points at the loader rather than the cause).
	 */
	private static void installClient() {
		ClientBindings.installClient();
	}

	/** Whether the client classes are present, without triggering a load failure either way. */
	private static boolean isClientPresent() {
		try {
			Class.forName("net.minecraft.client.Minecraft", false, NativeBootstrap.class.getClassLoader());
			return true;
		} catch (ClassNotFoundException | LinkageError expectedOnDedicatedServer) {
			return false;
		}
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}
}
