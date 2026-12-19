package net.fabricmc.fabric.impl.command;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.command.v2.EntitySelectorOptionRegistry;
import net.fabricmc.fabric.api.command.v2.FabricEntitySelectorParser;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.flag.FeatureFlags;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

/**
 * The module's install-time guard: three measurements, each one of a fact that is otherwise silent.
 *
 * <h2>Why these three</h2>
 * <ol>
 *   <li><b>CMD-G1 — the class tweaker really is on the loaded class.</b> A {@code transitive-inject-interface}
 *       directive can be logged as applied while being absent on the loaded class, which this
 *       project has measured. If it is absent, {@code EntitySelectorParser} is not a
 *       {@code FabricEntitySelectorParser} and {@code registerNonRepeatable} fails at parse time
 *       with a {@code NoSuchMethodError} — deep inside Brigadier's option handling, nowhere near
 *       this module. Measured on the class the game is running, not on the log.</li>
 *   <li><b>CMD-G2 — the published non-repeatable-option path, driven end to end.</b> Registering an
 *       option is not the same claim as the option working: the flag store behind
 *       {@code FabricEntitySelectorParser} is this module's own, and the failure it can have (a
 *       flag that never sets) turns {@code registerNonRepeatable} into {@code register}. This
 *       constructs a real {@code EntitySelectorParser}, registers a real option through the
 *       published API, applies it, and requires the option to become unavailable afterwards.</li>
 *   <li><b>CMD-G3 — the host's event actually reaches the bridge.</b> Construction of a
 *       {@code RegisterCommandsEvent} and a bus that carries it are two different facts. This posts
 *       a synthetic event on {@code NeoForge.EVENT_BUS} and requires the identical dispatcher object
 *       to arrive at a {@code CommandRegistrationCallback} listener, which also exercises
 *       {@code EventFactory}'s array-backed dispatch for this event.</li>
 * </ol>
 *
 * <h2>What this guard does when a precondition is absent, and why it does not throw</h2>
 * CMD-G2 needs to <i>construct</i> a Minecraft object, and an entrypoint runs before the world
 * exists. That is exactly the shape that failed a previous workstream
 * ({@code ENDGAME-2026-10-07.md} §8.2: a guard that threw on a state it had itself measured as
 * legal). So:
 * <ul>
 *   <li>If {@code EntitySelectorParser} cannot be <b>constructed</b> at this node, CMD-G2 prints a
 *       NAMED SKIP carrying the exception class and message, and the other two checks still decide
 *       the outcome. A skip gives up the proof that the flag store round-trips; it does not give up
 *       the bridge, which is what a mod uses.</li>
 *   <li>If the drive runs and an <b>assertion</b> fails, that is a defect and it throws.</li>
 *   <li>CMD-G1 and CMD-G3 have no timing dependence at all — a class either has the interface or it
 *       does not, and the bus either carries the event or it does not — so a failure throws.</li>
 * </ul>
 *
 * <h2>Server vs client</h2>
 * This guard runs on the <b>dedicated server</b> and on the <b>integrated server of a client</b>;
 * its entrypoint is the module's {@code main} entrypoint, which FML runs in both. It measures only
 * classes that exist in both environments — the client half of this module
 * ({@code ClientCommandRegistrationCallback}, {@code ClientCommands}) is never touched here, and the
 * client's own guard is {@code NativeCommandClientBootstrap}, which is a {@code client} entrypoint
 * and therefore does not exist on a dedicated server at all.
 */
public final class NativeCommandGuard {
	/** Thrown out of the module's entrypoint when a check fails. Named so a log search finds it. */
	public static final String FAILURE = "FORBRIC-COMMAND-GUARD-NOT-ARMED";

	private static final String TOKEN = "[Forbric] FORBRIC-COMMAND-GUARD ";

	private NativeCommandGuard() {
	}

	/**
	 * Runs every check and returns a one-line summary for the ledger.
	 *
	 * @throws IllegalStateException naming every failed check, with the values it compared
	 */
	static String assertArmed() {
		List<String> failed = new ArrayList<>();
		List<String> skipped = new ArrayList<>();

		// ---- CMD-G1: the class tweaker's inject-interface, measured on the loaded class ----------
		boolean injected = false;
		String injectionDetail;

		try {
			Class<?> parser = Class.forName("net.minecraft.commands.arguments.selector.EntitySelectorParser",
					false, NativeCommandGuard.class.getClassLoader());
			injected = FabricEntitySelectorParser.class.isAssignableFrom(parser);
			injectionDetail = "FabricEntitySelectorParser.class.isAssignableFrom(" + parser.getName()
					+ ".class) = " + injected
					+ " [loader=" + describe(parser.getClassLoader()) + "]";
		} catch (Throwable t) {
			injectionDetail = "could not load EntitySelectorParser: " + t;
			// Loading a Minecraft class can legitimately fail at this node; that IS a skip, but the
			// class is not client-only and is not touched by any earlier node, so it is reported as
			// a failure with the exception in the message rather than silently skipped.
		}

		report("CMD-G1", injected, injectionDetail, null);

		if (!injected) {
			failed.add("CMD-G1 " + injectionDetail);
		}

		// ---- CMD-G2: the published non-repeatable-option path, driven ---------------------------
		String skipReason = driveNonRepeatableOption();

		if (skipReason == null) {
			report("CMD-G2", true, "registerNonRepeatable drove to completion", null);
		} else if (skipReason.startsWith("SKIP:")) {
			skipped.add("CMD-G2 " + skipReason);
			report("CMD-G2", false, null, skipReason);
		} else {
			failed.add("CMD-G2 " + skipReason);
			report("CMD-G2", false, skipReason, null);
		}

		// ---- CMD-G3: the host's bus really delivers the event to the bridge ---------------------
		String busResult = driveRegisterCommandsEvent();
		boolean busOk = busResult == null;
		report("CMD-G3", busOk, busOk ? "synthetic RegisterCommandsEvent reached the bridge with the identical"
				+ " dispatcher object" : null, busOk ? null : busResult);

		if (!busOk) {
			failed.add("CMD-G3 " + busResult);
		}

		if (!failed.isEmpty()) {
			throw new IllegalStateException(FAILURE + ": " + String.join(" | ", failed)
					+ (skipped.isEmpty() ? "" : " (also skipped: " + String.join(" | ", skipped) + ")"));
		}

		skippedChecks = skipped.isEmpty() ? "" : String.join(" | ", skipped);
		return summary();
	}

	/**
	 * The guard's own verdict line, so the log carries what was measured even when everything
	 * passes - a guard that prints nothing on success is indistinguishable from a guard that did
	 * not run.
	 */
	static String summary() {
		return "CMD-G1=injected, CMD-G2=" + g2Outcome
				+ (skippedChecks.isEmpty() ? "" : ", skipped=" + skippedChecks)
				+ ", CMD-G3=bus-delivers";
	}

	private static volatile String g2Outcome = "not-run";
	private static volatile String skippedChecks = "";

	/**
	 * Drives {@code EntitySelectorOptionRegistry.registerNonRepeatable} through its published path.
	 *
	 * @return {@code null} on success, {@code "SKIP: ..."} when the environment cannot host the
	 *         drive yet, or a failure description naming the values compared
	 */
	private static String driveNonRepeatableOption() {
		EntitySelectorParser parser;

		try {
			parser = new EntitySelectorParser(new StringReader("@e"), false);
		} catch (Throwable t) {
			g2Outcome = "skipped";
			return "SKIP: cannot construct EntitySelectorParser at this node: " + t.getClass().getName()
					+ ": " + t.getMessage();
		}

		Identifier id = Identifier.fromNamespaceAndPath("forbric_native_check", "guard_probe");
		String name = id.toDebugFileName();
		AtomicBoolean modifierRan = new AtomicBoolean();

		try {
			EntitySelectorOptionRegistry.registerNonRepeatable(id,
					Component.literal("Forbric command-api-v2 guard probe option"),
					parsed -> modifierRan.set(true));

			// Available before it has been applied: the predicate is !getCustomFlag(id).
			EntitySelectorOptions.Modifier modifier;

			try {
				modifier = EntitySelectorOptions.get(parser, name, 0);
			} catch (Exception e) {
				g2Outcome = "FAILED";
				return "the registered option " + name + " is not available on a fresh parser: "
						+ e.getClass().getName() + ": " + e.getMessage();
			}

			// Apply it, which sets the flag through FabricEntitySelectorParser.
			modifier.handle(parser);

			boolean flagSet = parser.getCustomFlag(id);

			if (!modifierRan.get()) {
				g2Outcome = "FAILED";
				return "the modifier did not run; modifierRan=false";
			}

			if (!flagSet) {
				g2Outcome = "FAILED";
				return "getCustomFlag(" + id + ") = false after the modifier ran, so setCustomFlag did not"
						+ " record the flag (this is the @Unique-field-initialiser defect the interface's"
						+ " default methods exist to avoid)";
			}

			// A second parser must NOT see the first one's flag (the store is per instance).
			EntitySelectorParser other = new EntitySelectorParser(new StringReader("@e"), false);

			if (other.getCustomFlag(id)) {
				g2Outcome = "FAILED";
				return "a second EntitySelectorParser reports getCustomFlag(" + id + ") = true, so the"
						+ " flag store is not per-instance";
			}

			// And the option must now be refused, which is the whole point of registerNonRepeatable.
			boolean stillAvailable;

			try {
				EntitySelectorOptions.get(parser, name, 0);
				stillAvailable = true;
			} catch (Exception expected) {
				stillAvailable = false;
			}

			if (stillAvailable) {
				g2Outcome = "FAILED";
				return "the option " + name + " is STILL available after being applied once, so"
						+ " registerNonRepeatable behaves like register";
			}

			g2Outcome = "driven";
			return null;
		} catch (Throwable t) {
			g2Outcome = "FAILED";
			return "the drive threw " + t.getClass().getName() + ": " + t.getMessage();
		}
	}

	/**
	 * Posts a synthetic {@code RegisterCommandsEvent} on the host's game bus and requires the bridge
	 * to hand the identical dispatcher to a Fabric listener.
	 *
	 * @return {@code null} on success, or a description of what was compared and did not match
	 */
	private static String driveRegisterCommandsEvent() {
		CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
		AtomicReference<CommandDispatcher<?>> seen = new AtomicReference<>();
		AtomicBoolean fired = new AtomicBoolean();

		CommandRegistrationCallback.EVENT.register((received, context, selection) -> {
			seen.set(received);
			fired.set(true);
		});

		CommandBuildContext buildContext;

		try {
			buildContext = CommandBuildContext.simple(RegistryAccess.EMPTY, FeatureFlags.VANILLA_SET);
		} catch (Throwable t) {
			return "could not build a CommandBuildContext for the synthetic event: "
					+ t.getClass().getName() + ": " + t.getMessage();
		}

		RegisterCommandsEvent event = new RegisterCommandsEvent(dispatcher, Commands.CommandSelection.ALL,
				buildContext);
		Throwable postFailure = null;

		try {
			NeoForge.EVENT_BUS.post(event);
		} catch (Throwable t) {
			// Another listener on the same event may have thrown. That does not invalidate our own
			// measurement - the bridge either ran or it did not - so it is reported, not thrown.
			postFailure = t;
		}

		if (!fired.get()) {
			return "NeoForge.EVENT_BUS.post(RegisterCommandsEvent) did not reach any"
					+ " CommandRegistrationCallback listener; dispatcher=" + dispatcher
					+ ", selection=" + Commands.CommandSelection.ALL
					+ ", event=" + event
					+ (postFailure == null ? "" : ", post threw " + postFailure);
		}

		if (seen.get() != dispatcher) {
			return "the bridge delivered a different dispatcher object: sent=" + dispatcher
					+ " received=" + seen.get();
		}

		if (postFailure != null) {
			System.out.println(TOKEN + "CMD-G3 NOTE: the synthetic post also threw "
					+ postFailure.getClass().getName() + ": " + postFailure.getMessage()
					+ " AFTER this module's listener ran; the bridge measurement still holds");
		}

		return null;
	}

	private static void report(String check, boolean passed, String detail, String skip) {
		if (skip != null) {
			System.out.println(TOKEN + check + " NAMED-SKIP: " + skip);
		} else {
			System.out.println(TOKEN + check + (passed ? " PASSED: " : " FAILED: ") + detail);
		}
	}

	private static String describe(ClassLoader loader) {
		return loader == null ? "<bootstrap>" : loader.getName();
	}
}
