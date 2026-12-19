package net.fabricmc.fabric.impl.event.lifecycle;

import net.fabricmc.api.ModInitializer;

/**
 * The module's Fabric {@code main} entrypoint: the single point at which this module wires itself
 * to the host.
 *
 * <h2>Why an entrypoint and not a static initialiser or {@code @EventBusSubscriber}</h2>
 * <ul>
 *   <li>A {@code static {}} block runs on whichever thread first touches any class in the module,
 *       at whatever moment that happens. The module could then be half-wired while the first
 *       lifecycle event is already being dispatched — and the resulting behaviour would depend on
 *       class-loading order, which is exactly the kind of thing that produces an
 *       intermittent "my listener never ran".</li>
 *   <li>{@code @EventBusSubscriber} delegates the choice to FML's annotation scan. If the scan
 *       does not find the class — wrong mod id, wrong class-loader generation — registration
 *       silently does not happen, and the only symptom is that events do not arrive.</li>
 *   <li>An entrypoint is driven by Forbric's own runtime at a known node (P09,
 *       {@code FMLLoadCompleteEvent} is P14 so P09 precedes every lifecycle event this module
 *       wires), the call is visible in the fusion trace, and {@link #install()} is idempotent.</li>
 * </ul>
 *
 * <h2>Side split</h2>
 * {@link ClientBindings} is referenced only from {@link #installClient()}, which is called only
 * when {@code net.minecraft.client.Minecraft} is resolvable. On a dedicated server that class
 * does not exist, and because the reference sits inside a conditional <b>method call</b> rather
 * than in a shared method body, the JVM never has to resolve {@code ClientBindings} there. A mod
 * jar that references client-only classes is normal on both platforms; the difference is that
 * this module never <i>loads</i> them on the wrong side.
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
	 * @throws IllegalStateException if the module's own event ledger is inconsistent, or if an event
	 *         the ledger declares wired is supposed to be dispatched from a mixin and the mixin that
	 *         must carry it is missing, unlisted, not {@code required}, or no longer contains the
	 *         dispatch
	 */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		NativeEventProbe.assertArmed();

		System.out.println("[Forbric] fabric-lifecycle-events-v1 native: installing;"
				+ " classLoader=" + describeClassLoader());

		NativeEventBindings.installServer();

		if (isClientPresent()) {
			installClient();
		} else {
			System.out.println("[Forbric] fabric-lifecycle-events-v1 native: dedicated server side,"
					+ " client bindings not installed (net.minecraft.client.Minecraft is absent)");
		}

		installed = true;
		NativeEventProbe.markInstalled();

		System.out.println("[Forbric] fabric-lifecycle-events-v1 native: installed");
	}

	/**
	 * Wire the client-side events.
	 *
	 * <p>Separated into its own method so that the {@code ClientBindings} reference is only
	 * resolved when this method is actually called. That is the difference between "the class is
	 * in the jar" (harmless) and "the class was loaded on a dedicated server" (a
	 * {@code NoClassDefFoundError} whose stack trace points at the loader rather than the cause).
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
