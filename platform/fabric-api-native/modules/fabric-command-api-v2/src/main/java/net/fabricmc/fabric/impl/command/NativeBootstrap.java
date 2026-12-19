package net.fabricmc.fabric.impl.command;

import net.fabricmc.api.ModInitializer;

/**
 * The module's Fabric {@code main} entrypoint: the single point at which the server-visible half of
 * this module wires itself to the host.
 *
 * <h2>Why an entrypoint and not a static initialiser or {@code @EventBusSubscriber}</h2>
 * <ul>
 *   <li>A {@code static {}} block runs on whichever thread first touches any class in the module.
 *       Registering the host listener at that moment would make "is the bridge installed?" depend on
 *       class-loading order.</li>
 *   <li>{@code @EventBusSubscriber} delegates the choice to FML's annotation scan, and a scan that
 *       does not find the class leaves a module that installs nothing and reports nothing.</li>
 *   <li>An entrypoint is driven by Forbric's own runtime at a known node, the call is visible, and
 *       {@link #install()} is idempotent.</li>
 * </ul>
 *
 * <h2>Order, and why</h2>
 * The host listener is bound first because the guard's third measurement <i>drives</i> it: posting
 * a synthetic {@code RegisterCommandsEvent} and requiring the identical dispatcher to arrive is a
 * stronger statement than inspecting the code that binds it, and it cannot be made before the
 * binding exists. The guard then decides whether this entrypoint survives - so a module whose
 * bridge is not armed aborts here, at P09, before any mod's command is registered through it.
 *
 * <h2>This entrypoint on a server and on a client</h2>
 * {@code main} runs in both. Everything it touches - {@code RegisterCommandsEvent},
 * {@code Commands}, {@code EntitySelectorOptions}, {@code EntitySelectorParser} - exists on both,
 * and it touches <b>no</b> client class. The client-only half of the module
 * ({@code ClientCommandRegistrationCallback}, {@code ClientCommands},
 * {@code FabricClientCommandSource}) is wired by
 * {@code net.fabricmc.fabric.impl.command.client.NativeCommandClientBootstrap}, which is declared
 * as a {@code client} entrypoint and therefore never runs on a dedicated server.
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
	 * @throws IllegalStateException if the module's guard fails, naming every check that failed and
	 *         the values it compared
	 */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		NativeCommandBindings.install();

		String guard = NativeCommandGuard.assertArmed();

		System.out.println("[Forbric] FORBRIC-COMMAND-GUARD PASSED " + guard);
		System.out.println("[Forbric] fabric-command-api-v2 native: installed;"
				+ " classLoader=" + describeClassLoader()
				+ " entrypoints=main"
				+ " serverHalf=[CommandRegistrationCallback, ArgumentTypeRegistry,"
				+ " EntitySelectorOptionRegistry, FabricEntitySelectorParser]"
				+ " clientHalf=[withheld until the client entrypoint runs]");

		installed = true;
		NativeCommandProbe.markInstalled(guard);
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}
}
