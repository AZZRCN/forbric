package net.fabricmc.fabric.impl.lookup;

import net.fabricmc.api.ModInitializer;

/**
 * This module's Fabric {@code main} entrypoint, driven by Forbric's runtime at node P09.
 *
 * <p>Upstream's entrypoint is {@link ApiLookupImpl}, which registers one
 * {@code ServerLifecycleEvents.SERVER_STARTED} listener ({@code
 * EntityApiLookupImpl::checkSelfImplementingTypes}). Forbric drives the {@code main} entrypoint of
 * the jar, so {@code NativeBootstrap} is declared there and calls the upstream class rather than
 * replacing it - {@code ApiLookupImpl} stays present and functional for any mod that references it.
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

		System.out.println("[Forbric] fabric-api-lookup-api-v1 native: installing; classLoader="
				+ describeClassLoader());

		// Upstream's own initialiser, called rather than reimplemented: it registers the
		// self-implementing-entity check on ServerLifecycleEvents.SERVER_STARTED, which
		// fabric-lifecycle-events-v1 wires to NeoForge's ServerStartedEvent.
		new ApiLookupImpl().onInitialize();
		System.out.println("[Forbric] fabric-api-lookup-api-v1 native: ApiLookupImpl.onInitialize() ran"
				+ " (self-implementing-entity check registered on ServerLifecycleEvents.SERVER_STARTED)");

		for (String name : NativeLookupProbe.declared()) {
			System.out.println("[Forbric] fabric-api-lookup-api-v1 native: declared divergence " + name);
		}

		installed = true;
		System.out.println("[Forbric] fabric-api-lookup-api-v1 native: installed");
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}
}
