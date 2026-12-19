package net.fabricmc.fabric.impl.command.client;

import com.mojang.brigadier.CommandDispatcher;

import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.impl.command.NativeCommandDivergences;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * The client half's host integration: one game-bus listener on
 * {@code RegisterClientCommandsEvent}.
 *
 * <h2>Which host facility, where it lives, and how it was measured</h2>
 * <ol>
 *   <li>{@code net.neoforged.neoforge.client.event.RegisterClientCommandsEvent} extends
 *       {@code net.neoforged.bus.api.Event} and implements nothing else — measured with
 *       {@code javap -v -p} of the deployed universal jar: {@code super_class: net/neoforged/bus/api/Event},
 *       no interfaces. It is <b>not</b> an {@code IModBusEvent}, so it is reachable from a normal
 *       game-bus listener.</li>
 *   <li>It is posted on {@code NeoForge.EVENT_BUS} from
 *       {@code ClientCommandHandler.mergeServerCommands(CommandDispatcher, CommandBuildContext)},
 *       with a freshly built dispatcher and the same
 *       {@code CommandBuildContext.simple(registryAccess, enabledFeatures)} construction upstream's
 *       mixin makes.</li>
 *   <li>{@code mergeServerCommands} is called from the deployed
 *       {@code ClientPacketListener.handleCommands} — the host patches that method to
 *       {@code this.commands = ClientCommandHandler.mergeServerCommands(this.commands, ctx)} — which
 *       is where upstream's {@code ClientPacketListenerMixin} merges with
 *       {@code ClientCommandInternals.addCommands}. It is also called from the login path. So this
 *       listener runs at both of the moments the client command tree is built.</li>
 * </ol>
 *
 * <h2>The two things that differ, both named</h2>
 * <ul>
 *   <li><b>{@code CLIENT_CALLBACK_PER_TREE_REBUILD}.</b> Upstream fires the callback once per join
 *       ({@code handleLogin} RETURN) into a dispatcher it keeps, and separately merges that
 *       dispatcher into the tree at {@code handleCommands} RETURN. Here the host rebuilds the
 *       dispatcher from scratch on every rebuild, so the callback is fired on every rebuild. For the
 *       normal usage - a listener registered with {@code ClientCommandRegistrationCallback.EVENT.register}
 *       that registers a node and returns - the resulting tree is identical, because every rebuild
 *       gets a fresh dispatcher and the listener is called before it is merged. What differs is a
 *       callback with side effects, and a mod that captured the dispatcher once: it sees more calls
 *       and a different object.</li>
 *   <li><b>{@code CLIENT_SOURCE_TYPE}.</b> The source a client command is executed with is
 *       {@code net.neoforged.neoforge.client.ClientCommandSourceStack}, made into a
 *       {@code FabricClientCommandSource} by this module's one client mixin, rather than the game's
 *       {@code ClientSuggestionProvider}. Every method of the interface answers the same thing;
 *       {@code attended()} answers {@code true}, which is what upstream's provider answers for the
 *       dispatcher the player's own commands are executed from.</li>
 * </ul>
 */
public final class ClientCommandBridge {
	private static volatile boolean installed;

	private ClientCommandBridge() {
	}

	/** Binds the Fabric client event to the host's client event. Idempotent. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		NeoForge.EVENT_BUS.addListener(RegisterClientCommandsEvent.class,
				ClientCommandBridge::onRegisterClientCommands);
		installed = true;

		System.out.println("[Forbric] fabric-command-api-v2 native (client): registered"
				+ " ClientCommandRegistrationCallback.EVENT <- neo RegisterClientCommandsEvent"
				+ " (NeoForge.EVENT_BUS, posted by ClientCommandHandler.mergeServerCommands)");
	}

	@SuppressWarnings("unchecked")
	static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
		// The host's dispatcher is a CommandDispatcher<CommandSourceStack> by declaration and a
		// plain CommandDispatcher at run time, so the cast is a compile-time-only re-typing: the
		// nodes a mod adds are executed by the host's own local client-command path, against a
		// ClientCommandSourceStack that this module makes a FabricClientCommandSource.
		CommandDispatcher<FabricClientCommandSource> dispatcher =
				(CommandDispatcher<FabricClientCommandSource>)(CommandDispatcher<?>)event.getDispatcher();

		ClientCommandInternals.setActiveDispatcher(dispatcher);
		ClientCommandRegistrationCallback.EVENT.invoker().register(dispatcher, event.getBuildContext());
	}

	/** The names this bridge's divergences are recorded under. */
	public static final String DIVERGENCE_CALLBACK_PER_TREE_REBUILD =
			NativeCommandDivergences.CLIENT_CALLBACK_PER_TREE_REBUILD;

	/** The name of the source-type divergence. */
	public static final String DIVERGENCE_SOURCE_TYPE = NativeCommandDivergences.CLIENT_SOURCE_TYPE;
}
