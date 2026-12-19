package net.fabricmc.fabric.impl.command.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.impl.command.NativeCommandProbe;

/**
 * The module's Fabric {@code client} entrypoint.
 *
 * <h2>Server vs client, explicitly</h2>
 * This class is declared under {@code entrypoints.client} in {@code fabric.mod.json} and references
 * {@code ClientModInitializer}. On a <b>dedicated server</b> FML does not run it and this class is
 * never loaded, so nothing in this package — including the one client mixin, whose config is
 * declared {@code environment: client} — is applied. On a <b>client</b> it runs after the client's
 * mods are constructed, and it is the only place the client half is wired.
 *
 * <h2>What it measures, and what it refuses to pretend to measure</h2>
 * <ol>
 *   <li><b>CMD-C1</b> — the client mixin really is on the loaded class:
 *       {@code FabricClientCommandSource.class.isAssignableFrom(ClientCommandSourceStack.class)},
 *       measured on the class the game is running. The mixin's only effect is the interface
 *       declaration plus six method bodies, so nothing else would notice its absence: the first
 *       client command a player ran would fail with {@code ClassCastException} inside Brigadier.
 *       The class is loaded with {@code initialize = false}, because this guard must not force a
 *       Minecraft class's static initialiser at a node where the game is not yet up.</li>
 *   <li><b>CMD-C2</b> — the replay is armed and still refuses to guess: before any world is joined
 *       there is no client connection, so {@code ClientCommands.refreshCommandCompletions()} must
 *       throw {@code IllegalStateException} naming the missing {@code minecraft:commands} packet —
 *       and it must NOT throw {@code UnsupportedOperationException}. The distinction is the whole
 *       assertion: the old refusal threw {@code UnsupportedOperationException}, so a check that
 *       accepted either type would pass on the very implementation this one replaces.</li>
 *   <li><b>A NAMED SKIP for the live drive.</b> Everything else about the client half needs a
 *       server connection and a live {@code ClientCommandSourceStack}: the callback only fires when
 *       the host merges a command tree, which needs a join. That is exactly the case where a guard
 *       must be inert-but-loud rather than throw — an entrypoint runs long before the world exists,
 *       and a guard that threw here would fail a launch on a state it had itself measured as legal.
 *       So the guard prints what it did not drive, and the module's ledger says the same thing.</li>
 * </ol>
 */
public final class NativeCommandClientBootstrap implements ClientModInitializer {
	/** Thrown out of the client entrypoint when a check fails. */
	public static final String FAILURE = "FORBRIC-COMMAND-CLIENT-GUARD-NOT-ARMED";

	private static final String TOKEN = "[Forbric] FORBRIC-COMMAND-CLIENT-GUARD ";

	private static volatile boolean installed;

	public NativeCommandClientBootstrap() {
		// Fabric instantiates entrypoint classes reflectively through their no-arg constructor.
	}

	@Override
	public void onInitializeClient() {
		install();
	}

	/** Wire the client half. Idempotent, and loud on failure. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		StringBuilder failures = new StringBuilder();

		// ---- CMD-C1: the client mixin, on the loaded class -------------------------------------
		boolean sourceBridged = false;
		String sourceDetail;

		try {
			Class<?> stack = Class.forName("net.neoforged.neoforge.client.ClientCommandSourceStack", false,
					NativeCommandClientBootstrap.class.getClassLoader());
			sourceBridged = FabricClientCommandSource.class.isAssignableFrom(stack);
			sourceDetail = "FabricClientCommandSource.class.isAssignableFrom(" + stack.getName()
					+ ".class) = " + sourceBridged;
		} catch (Throwable t) {
			sourceDetail = "could not load ClientCommandSourceStack (initialize=false): "
					+ t.getClass().getName() + ": " + t.getMessage();
		}

		System.out.println(TOKEN + "CMD-C1 " + (sourceBridged ? "PASSED: " : "FAILED: ") + sourceDetail);

		if (!sourceBridged) {
			failures.append("CMD-C1 ").append(sourceDetail).append(" | ");
		}

		// ---- CMD-C2: the replay is armed and refuses to guess --------------------------------
		String refusalDetail;

		try {
			ClientCommands.refreshCommandCompletions();
			refusalDetail = "ClientCommands.refreshCommandCompletions() returned normally before any world"
					+ " was joined; there is no connection and no retained command packet at this node, so"
					+ " it must not silently do nothing";
		} catch (UnsupportedOperationException obsolete) {
			// TYPE-STRICT, and this branch is the point: the implementation this replaces threw exactly
			// this, so accepting it - or accepting "any RuntimeException" - would pass on the old code.
			refusalDetail = "still throws UnsupportedOperationException; the expired refusal is back ("
					+ obsolete.getMessage() + ")";
		} catch (IllegalStateException expected) {
			String message = expected.getMessage() == null ? "" : expected.getMessage();

			if (message.contains("minecraft:commands")
					&& message.contains("refreshCommandCompletions")) {
				refusalDetail = null;
			} else {
				refusalDetail = "the IllegalStateException does not name the missing"
						+ " minecraft:commands packet and the method; it says: " + message;
			}
		} catch (Throwable other) {
			refusalDetail = "refreshCommandCompletions() threw " + other.getClass().getName() + ": "
					+ other.getMessage() + " instead of an IllegalStateException naming the missing"
					+ " minecraft:commands packet";
		}

		System.out.println(TOKEN + "CMD-C2 " + (refusalDetail == null ? "PASSED: " : "FAILED: ")
				+ (refusalDetail == null
						? "ClientCommands.refreshCommandCompletions() throws IllegalStateException naming"
								+ " the missing minecraft:commands packet (not UnsupportedOperationException),"
								+ " so the replay is armed and the expired refusal is gone"
						: refusalDetail));

		if (refusalDetail != null) {
			failures.append("CMD-C2 ").append(refusalDetail).append(" | ");
		}

		if (failures.length() > 0) {
			throw new IllegalStateException(FAILURE + ": " + failures);
		}

		ClientCommandBridge.install();

		// ---- CMD-C3: NAMED SKIP, deliberately not a throw --------------------------------------
		System.out.println(TOKEN + "CMD-C3 NAMED-SKIP: the live drive (that a registered client command"
				+ " reaches a player's command tree and executes against a ClientCommandSourceStack) needs"
				+ " a server connection, which does not exist at this node. It is measured by"
				+ " probe/run-native-fabric-client.ps1 instead. On a dedicated server this whole class"
				+ " and the client half do not exist at all.");

		String summary = "CMD-C1=source-bridged, CMD-C2=expired-refusal-throws-IllegalState,"
				+ " CMD-C3=SKIPPED-no-connection";
		NativeCommandProbe.markClientInstalled(summary);
		installed = true;

		System.out.println("[Forbric] FORBRIC-COMMAND-CLIENT-GUARD PASSED " + summary);
		System.out.println("[Forbric] fabric-command-api-v2 native (client): installed;"
				+ " classLoader=" + describeClassLoader()
				+ " source=" + "net.neoforged.neoforge.client.ClientCommandSourceStack"
				+ " activeDispatcher=null-until-first-RegisterClientCommandsEvent");
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeCommandClientBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}
}
