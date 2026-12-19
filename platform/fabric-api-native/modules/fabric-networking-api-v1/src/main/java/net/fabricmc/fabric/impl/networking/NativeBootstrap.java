package net.fabricmc.fabric.impl.networking;

import net.fabricmc.api.ModInitializer;

/**
 * This module's Fabric {@code main} entrypoint — the single point at which it wires itself to the
 * host, driven by Forbric's runtime at node P09 and visible in the fusion trace.
 *
 * <h2>The timing fact that shapes this whole module</h2>
 * P09 is {@code FMLCommonSetupEvent}. On the deployed host the registration window is still
 * <b>open</b> at that node (measured: {@code hostRegistrationWindowOpen=true}), because
 * {@code NetworkRegistry.setup()} is the last step of {@code CommonModLoader.load()}, not of
 * {@code begin()}. A Fabric mod's {@code onInitialize} registration therefore takes the host's own
 * public path unchanged. What does arrive later is a game-init registration such as litematica's
 * {@code onGameInit}, which runs inside {@code Minecraft.<init>} after
 * {@code ClientModLoader.finish()} closed the window; the first direction of such an id takes the
 * release-lock path, and a second direction of the same id is upgraded until the first connection
 * begins its configuration phase. {@link HostPayloadBridge} documents the measured call chain, the two
 * deadlines and what this module does about each, and {@link PayloadTypeRegistryImpl} proves every
 * registration afterwards through the host's public codec accessor.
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

	/** Wire this module to NeoForge. Idempotent, and loud on failure. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		NetworkingProbe.assertLedgerConsistent();

		System.out.println("[Forbric] fabric-networking-api-v1 native: installing; classLoader="
				+ describeClassLoader() + " hostRegistrationWindowOpen=" + HostPayloadBridge.windowOpen());

		if (HostPayloadBridge.windowOpen()) {
			// A measurement, not a divergence: at P09 on the deployed host the window is still open,
			// so this module's registrations take the host's own public path unchanged.
			System.out.println("[Forbric] fabric-networking-api-v1 native: hostRegistrationWindowOpen=true, so"
					+ " payload registrations take the host's own public NetworkRegistry.register path unchanged");
		} else {
			NetworkingProbe.reportOnce("window-closed",
					"NeoForge's payload-registration window is already CLOSED when this module installs at P09;"
							+ " registrations from here on are made by releasing the host's static lock for the"
							+ " duration of each call, and each one says so. " + HostPayloadBridge.WINDOW_REASON);
		}

		NetworkingBindings.installServer();

		// A silent inject-interface failure is invisible to every static check and shows up as a
		// ClassCastException during a player login, so it is asserted here and throws on the spot.
		ConfigurationTaskInjectionGuard.assertInjected();

		if (isClientPresent()) {
			installClient();
		} else {
			System.out.println("[Forbric] fabric-networking-api-v1 native: dedicated server side;"
					+ " client bindings not installed (net.minecraft.client.Minecraft is absent)");
		}

		installed = true;
		NetworkingProbe.markInstalled();
		System.out.println("[Forbric] fabric-networking-api-v1 native: installed; registered payload types="
				+ NetworkingImpl.allTypes().size());
	}

	/**
	 * Wire the client-side events.
	 *
	 * <p>Separated into its own method so the reference is only resolved when this method is
	 * actually called: "the class is in the jar" is harmless, "the class was loaded on a dedicated
	 * server" is a {@code NoClassDefFoundError} whose stack trace points at the loader rather than
	 * the cause.
	 */
	private static void installClient() {
		NetworkingClientBindings.install();
	}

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
