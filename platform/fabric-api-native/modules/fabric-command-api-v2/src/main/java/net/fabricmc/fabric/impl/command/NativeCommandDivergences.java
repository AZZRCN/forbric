package net.fabricmc.fabric.impl.command;

/**
 * Every divergence and refusal this module declares, as a stable name that appears identically in
 * the code, in the runtime notices and in {@code fabric.mod.json}. One place, so a name cannot be
 * printed at runtime and then quietly renamed in the metadata.
 *
 * <p>Deliberately in the common half: the shutdown ledger runs on a dedicated server too, and it
 * must not load a client-only class to name a client-only divergence.
 */
public final class NativeCommandDivergences {
	/** Server: Fabric's callbacks run inside NeoForge's RegisterCommandsEvent dispatch. */
	public static final String CALLBACK_INSIDE_HOST_EVENT =
			"fabric-command-api-v2-callback-runs-inside-RegisterCommandsEvent";

	/** Client: the callback fires once per command-tree rebuild, not once per join. */
	public static final String CLIENT_CALLBACK_PER_TREE_REBUILD =
			"fabric-command-api-v2-client-callback-fires-per-tree-rebuild";

	/** Client: the source object is NeoForge's ClientCommandSourceStack, not ClientSuggestionProvider. */
	public static final String CLIENT_SOURCE_TYPE =
			"fabric-command-api-v2-client-source-is-ClientCommandSourceStack";

	/**
	 * Client: a refresh re-fires every {@code ClientCommandRegistrationCallback}.
	 *
	 * <p>Upstream implements {@code ClientCommands.refreshCommandCompletions()} by re-invoking
	 * {@code ClientPacketListener.handleCommands} with the last {@code ClientboundCommandsPacket} it
	 * captured. On this host that method is public, so this module reproduces the replay — the packet
	 * is captured at the HEAD of {@code handleCommands} in a {@code @Unique} mixin field and read back
	 * through {@code LastReceivedCommandsPacketAccessor}.
	 *
	 * <p>What differs is inside the method: the deployed host patches
	 * {@code handleCommands} to {@code this.commands = ClientCommandHandler.mergeServerCommands(...)},
	 * and {@code mergeServerCommands} <b>posts {@code RegisterClientCommandsEvent}</b> on every call.
	 * So a replay re-fires every {@code ClientCommandRegistrationCallback} listener, where upstream
	 * re-merges its already-built dispatcher without firing a single callback again.
	 *
	 * <p>Practical consequence: a listener that registers a command unconditionally is simply called
	 * again into a fresh dispatcher, so the resulting tree is identical and no command is duplicated.
	 * A listener with side effects (logging, counters, one-shot setup) runs them again on every
	 * refresh. A listener whose registration depends on mutable state is re-evaluated, which is what
	 * lets a refresh reveal a command the first tree build hid — a behaviour upstream's method does
	 * not provide.
	 */
	public static final String REFRESH_REPOSTS_REGISTRATION_EVENT =
			"fabric-command-api-v2-client-refresh-reposts-RegisterClientCommandsEvent";

	/**
	 * Server: the second statement of {@code ArgumentTypeRegistry.registerArgumentType} cannot run,
	 * because the built-in registry is frozen before any Fabric entrypoint.
	 *
	 * <p>Measured on a live dedicated server, not reasoned about:
	 * {@code Registry.register(BuiltInRegistries.COMMAND_ARGUMENT_TYPE, …)} throws
	 * {@code IllegalStateException: Registry is already frozen}. The map half succeeds. Upstream's own
	 * two statements are kept unchanged: making the second silent would change an answer. Measured
	 * offset chain: {@code Main.main} 309 {@code Bootstrap.bootStrap()} → 74
	 * {@code BuiltInRegistries.bootStrap()} = {@code createContents(); freeze(); validate(REGISTRY)};
	 * {@code Main.main} 339 {@code ServerModLoader.load}. NOT claimed: that this is Forbric-specific —
	 * upstream Fabric was not run. Standalone record: see the module's evidence document.
	 */
	public static final String ARGUMENT_TYPE_REGISTRY_WRITE_THROWS =
			"fabric-command-api-v2-argument-type-registry-write-throws-at-entrypoint";

	private NativeCommandDivergences() {
	}
}
