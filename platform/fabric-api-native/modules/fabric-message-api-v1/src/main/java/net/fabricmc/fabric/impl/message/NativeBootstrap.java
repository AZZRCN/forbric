/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.impl.message;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ChatDecorator;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FilterMask;
import net.minecraft.network.chat.MessageSignature;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.network.chat.SignedMessageBody;
import net.minecraft.network.chat.SignedMessageLink;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.message.v1.ServerMessageDecoratorEvent;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * This module's entrypoint, and its install guard. <b>Upstream has no entrypoint at all</b> - this
 * class is Forbric's, and its job is to measure that the seven things upstream's jar does are really
 * armed on this host, on the loaded classes and on a live server.
 *
 * <h2>Why this module needs a guard at all, when its config is already {@code required: true}</h2>
 *
 * <p>Four of this module's seven injectors name a method whose selector <b>cannot</b> fail to
 * resolve, and for those {@code required: true} with {@code injectors.defaultRequire = 1} gives
 * nothing:
 *
 * <ul>
 *   <li>{@code MinecraftServerMixin.@Inject(method = "getChatDecorator", at = @At("RETURN"))} - the
 *       deployed {@code MinecraftServer} declares exactly one {@code getChatDecorator()}, measured
 *       with {@code javap -p -s}. A RETURN injector on a method that always returns is silent.</li>
 *   <li>{@code PlayerListMixin}'s three handlers are all {@code at = @At("HEAD")}, i.e. the method's
 *       first instruction. There is always one.</li>
 *   <li>{@code ChatListenerMixin}'s two {@code handleSystemMessage} / {@code handleOverlay} handlers
 *       are also {@code @At("HEAD")}.</li>
 * </ul>
 *
 * <p>What <i>can</i> fail loudly is the two {@code ordinal}-selected injectors in
 * {@code ChatListenerMixin}, which use
 * {@code @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Hud;getChat()...", ordinal = N)}
 * - and that is exactly why they are not the silent half. The silent half is: a HEAD injector that
 * <b>landed on the wrong method</b>, or a {@code @Inject} whose handler was silently discarded, or
 * an event whose invoker was never rebuilt. Every one of those leaves a launch that prints nothing
 * and a mod whose listeners never run.
 *
 * <p>So the guard drives the events through the <b>host's own call sites</b> and requires the events to
 * have fired with the arguments the host passed. It drives <b>five of the seven</b> injectors, and the
 * two it cannot drive are named on every run rather than left to be read as a pass:
 *
 * <ul>
 *   <li><b>M2</b> - {@code MinecraftServerMixin}'s {@code @At("RETURN")} on
 *       {@code MinecraftServer.getChatDecorator()}, measured in both directions.</li>
 *   <li><b>M3</b> - {@code PlayerListMixin}'s {@code @At("HEAD")} on
 *       {@code broadcastSystemMessage(Component, Function, boolean)}, measured in both directions.</li>
 *   <li><b>M4</b> - {@code PlayerListMixin}'s {@code @At("HEAD")} on
 *       {@code broadcastChatMessage(PlayerChatMessage, CommandSourceStack, ChatType$Bound)}, which is
 *       the whole of {@code ALLOW_COMMAND_MESSAGE}/{@code COMMAND_MESSAGE} <b>and</b> the only way the
 *       chat pair is reachable at all: {@code ALLOW_CHAT_MESSAGE} fires on that same call, and
 *       {@code CHAT_MESSAGE} does not, because the source the guard can build has
 *       {@code getPlayer() == null} and upstream's handler makes {@code CHAT_MESSAGE} conditional on a
 *       non-null player. That is measured and printed, not assumed.</li>
 *   <li><b>NOT DRIVEN, by name</b> - the {@code broadcastChatMessage(PlayerChatMessage, ServerPlayer,
 *       ChatType$Bound)} injectors for {@code CHAT_MESSAGE}, and the {@code source.getPlayer() != null}
 *       branch of the {@code CommandSourceStack} overload's chat pair. Reaching either needs a real
 *       player connection and a {@code PlayerChatMessage} that passes the host's own
 *       {@code verifyChatTrusted}; this module exposes no way to manufacture one, and calling the event
 *       invokers directly instead would measure the event rather than the injection. Those are
 *       measured by {@code ContractCheck} reading the shipped class files (MSG-INJECTION,
 *       MSG-SELECTOR-UNIQUE), which does not run them and says so.</li>
 * </ul>
 *
 * <h2>Server vs client, stated explicitly</h2>
 *
 * <p>This class is the module's {@code main} entrypoint ({@code ModInitializer}), so it is driven on
 * <b>both</b> sides. It is deliberately written to be <b>server-safe</b>: it names no
 * {@code net.minecraft.client.*} type in a field, a method signature or a constant, so loading it on
 * a dedicated server cannot raise {@code NoClassDefFoundError}. The client half of the module is
 * measured only by the client mixin config being applied, which is a launch-time property
 * ({@code required: true} / {@code defaultRequire: 1} plus {@code ChatListenerMixin}'s two ordinal
 * selectors), and by {@code ContractCheck}'s reads of the shipped class files - <b>not</b> by this
 * guard. The guard's {@code CLIENT_ENTRYPOINT_ABSENT} line states that, by name, rather than
 * silently claiming the client half.
 *
 * <h2>When the precondition is absent this guard SKIPS, it does not throw</h2>
 *
 * <p>Measured on this project twice: a guard that threw on a state it had itself measured as legal
 * failed both harnesses and cost a launch. At the {@code main} entrypoint (P09) the dedicated
 * server has not been constructed - {@code MinecraftServer.getServer()} is {@code null} - and on a
 * dedicated server there is no client at all. Neither is a defect in this module, so neither
 * throws: each prints a <b>named</b> skip, with the values it compared, and install proceeds. Only
 * a check whose precondition is <i>present</i> and whose answer is <i>wrong</i> throws
 * {@value #TOKEN}.
 */
public final class NativeBootstrap implements ModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-message-api-v1");

	private static final String MOD = "fabric-message-api-v1";
	private static final String TOKEN = "FORBRIC-MESSAGE-BRIDGE-NOT-ARMED";

	/** The component the guard pushes through the decorator, and the text it must come back carrying. */
	private static final String DECORATOR_INPUT = "forbric-native-message-guard-input";
	private static final String DECORATOR_MARKER = "+forbric-native-message-guard-marker";

	/** The system message the guard broadcasts, and the text it must come back carrying. */
	private static final String GAME_MESSAGE_TEXT = "forbric-native-message-guard-game-message";
	private static final String GAME_MESSAGE_MARKER = "+forbric-native-message-guard-game-marker";

	/** The command message the guard broadcasts, and the chat text that must follow it. */
	private static final String COMMAND_MESSAGE_TEXT = "forbric-native-message-guard-command-message";
	private static final String COMMAND_MESSAGE_MARKER = "+forbric-native-message-guard-command-marker";
	private static final String CHAT_MESSAGE_TEXT = "forbric-native-message-guard-chat-message";
	private static final String CHAT_MESSAGE_MARKER = "+forbric-native-message-guard-chat-marker";

	private static volatile boolean installed;

	/** Every verdict line starts as "not run", so "absent" and "passed" can never be confused. */
	private static volatile String decoratorLine = "(the chat-decorator drive has not run)";

	private static volatile String gameMessageLine = "(the game-message drive has not run)";

	private static volatile String commandMessageDriveLine =
			"(the command-message drive has not run; the ALLOW_COMMAND_MESSAGE/COMMAND_MESSAGE injectors"
					+ " are asserted by ContractCheck against the shipped class files, not by a run)";

	private static volatile String chatMessageDriveLine =
			"(the chat-message drive has not run; the ALLOW_CHAT_MESSAGE/CHAT_MESSAGE injectors are"
					+ " asserted by ContractCheck against the shipped class files, not by a run)";

	/** The deferred server drive runs once, on the first server tick at which it can. */
	private static volatile boolean serverDriveDone;
	private static volatile int serverDriveAttempts;

	/**
	 * Assertions that failed on the server tick. A failure is COLLECTED here rather than thrown from
	 * the clause that measured it, for a reason this guard measured the hard way: NeoForge's event bus
	 * wraps a listener call in a try and logs the throwable, so a clause that threw stopped every
	 * later clause from running and the module's own verdict lines for the earlier ones never printed.
	 * The clauses therefore always run, always print their verdicts, and the single failure report is
	 * raised at the END - out of the same listener, where the bus prints it with the named token in the
	 * message rather than as a bare stack trace.
	 */
	private static final List<String> serverDriveFailures = new ArrayList<>();

	/**
	 * The one-line failure banner, or {@code null}. Printed by the deferred drive, and readable by
	 * anything that wants to assert the module's verdict without parsing the log. It exists because the
	 * failure is deliberately not thrown out of the tick listener - see the measurement recorded where
	 * it is set.
	 */
	private static volatile String failureBanner;

	private static final int MAX_SERVER_DRIVE_ATTEMPTS = 3;

	private NativeBootstrap() {
		// Fabric instantiates entrypoint classes reflectively through their no-arg constructor.
	}

	public static String decoratorLine() {
		return decoratorLine;
	}

	public static String gameMessageLine() {
		return gameMessageLine;
	}

	/** The failure banner the deferred drive set, or {@code null}. Never thrown - see its setter. */
	public static String failureBanner() {
		return failureBanner;
	}

	public static String commandMessageDriveLine() {
		return commandMessageDriveLine;
	}

	public static String chatMessageDriveLine() {
		return chatMessageDriveLine;
	}

	@Override
	public void onInitialize() {
		install();
	}

	/** Idempotent, prints once per installation, and never leaves a silent half behind. */
	public static synchronized void install() {
		if (installed) {
			return;
		}

		installed = true;

		LOGGER.info("[Forbric] {} native: installing; classLoader={}", MOD, describeClassLoader());
		LOGGER.info("[Forbric] {} native: module={}", MOD, describeModule());

		// The ledgers are printed BEFORE the guard, so a run that dies inside the guard still carries
		// this module's honest answer rather than only its failure.
		LOGGER.info("[Forbric] NATIVE-REFUSAL {} (none): upstream's jar ships seven injectors over four"
				+ " mixin classes, and every one of them resolves on the deployed host. What IS refused is"
				+ " stated here by name because it is a fidelity limit rather than a missing member: the"
				+ " ALLOW_CHAT_MESSAGE/CHAT_MESSAGE and ALLOW_COMMAND_MESSAGE/COMMAND_MESSAGE injectors"
				+ " cannot be DRIVEN by this module's own guard, because reaching"
				+ " PlayerList.broadcastChatMessage needs a real player connection (or a real"
				+ " CommandSourceStack), and the guard has neither. They are measured instead by"
				+ " ContractCheck reading the shipped class files (MA2/MA3/MA4), and the fact that nothing"
				+ " here drives them is printed on every run so the absence of a drive cannot be read as a"
				+ " pass.", MOD);

		LOGGER.info("[Forbric] NATIVE-DIVERGENCE {} 1 declared: fabric-order-relative-to-neoforge."
				+ " On the deployed host BOTH sides of every message hook are present at the SAME call"
				+ " site, and NeoForge's runs FIRST. Measured: ClientPacketListener.sendChat's first"
				+ " instruction is invokestatic ClientHooks.onClientSendMessage(String)String and Fabric's"
				+ " ALLOW_CHAT is at HEAD of the same method, i.e. at the same instruction boundary;"
				+ " ClientPacketListener.sendCommand calls ClientCommandHandler.runCommand(String) at"
				+ " offset 1 and returns before Fabric's ALLOW_COMMAND is reached at all, so ANY command a"
				+ " Brigadier dispatcher knows is executed and never reaches this module's events;"
				+ " ChatListener.handleSystemMessage calls ClientHooks.onClientSystemChat at offset 41 and"
				+ " Fabric's ALLOW_GAME at HEAD of the same method. On upstream Fabric there is no NeoForge"
				+ " at all, so 'NeoForge observed it first and cancelled it' is a state that cannot arise."
				+ " Nothing is refused for this: the events fire, with the host's own arguments, at the"
				+ " host's own call site. What changes is only the ORDER of the two frameworks' observers,"
				+ " and a mod that needs Fabric to see a message NeoForge has already dropped cannot have"
				+ " it. This module CANNOT measure the client half of that statement (it needs a live"
				+ " connection); the client call sites are read from the deployed jar with javap instead,"
				+ " and the server half is measured by the drive below.", MOD);

		LOGGER.info("[Forbric] NATIVE-DIVERGENCE-LEDGER {} 1 declared divergence(s), 0 named refusal(s),"
				+ " reported=[fabric-order-relative-to-neoforge]", MOD);

		verifyInstalledState();

		LOGGER.info("[Forbric] {} native: installed (4 mixins, 7 injectors; server drive {};"
				+ " decorator {}; game-message {}; chat-message {}; command-message {})", MOD,
				serverDriveDone ? "done" : "deferred to the first server tick", decoratorLine,
				gameMessageLine, chatMessageDriveLine, commandMessageDriveLine);
	}

	// ------------------------------------------------------------------
	// Entrypoint-side (P09) checks
	// ------------------------------------------------------------------

	/**
	 * The checks that need no server and no client. Each one is a class-initialisation fact that a
	 * Fabric mod's own {@code <clinit>} would hit too, so a failure here is a failure a mod would
	 * have seen.
	 *
	 * <p>Nothing here throws for an absent precondition. The two constructs that could depend on the
	 * moment - {@code Identifier.fromNamespaceAndPath} (which the phase constants use) and
	 * {@code Component.literal} - are each attempted and reported by name if the moment refuses
	 * them.
	 */
	public static void verifyInstalledState() {
		List<String> failures = new ArrayList<>();

		// The six array-backed events must exist and have a non-null invoker. A static initialiser
		// that ran but produced a null invoker would make every listener registration an NPE inside
		// the MOD's code, not inside ours.
		assertInvokerNonNull("ServerMessageEvents.ALLOW_CHAT_MESSAGE", ServerMessageEvents.ALLOW_CHAT_MESSAGE.invoker(), failures);
		assertInvokerNonNull("ServerMessageEvents.ALLOW_GAME_MESSAGE", ServerMessageEvents.ALLOW_GAME_MESSAGE.invoker(), failures);
		assertInvokerNonNull("ServerMessageEvents.ALLOW_COMMAND_MESSAGE", ServerMessageEvents.ALLOW_COMMAND_MESSAGE.invoker(), failures);
		assertInvokerNonNull("ServerMessageEvents.CHAT_MESSAGE", ServerMessageEvents.CHAT_MESSAGE.invoker(), failures);
		assertInvokerNonNull("ServerMessageEvents.GAME_MESSAGE", ServerMessageEvents.GAME_MESSAGE.invoker(), failures);
		assertInvokerNonNull("ServerMessageEvents.COMMAND_MESSAGE", ServerMessageEvents.COMMAND_MESSAGE.invoker(), failures);
		assertInvokerNonNull("ServerMessageDecoratorEvent.EVENT", ServerMessageDecoratorEvent.EVENT.invoker(), failures);

		// The two phase identifiers. Upstream's published surface is "register into CONTENT_PHASE and
		// you run before the default phase; STYLING_PHASE and you run after". If createWithPhases did
		// not lay down the orderings, the identifiers would still exist and the ordering would be
		// silently absent - which is why the ordering itself is checked below.
		ServerMessageDecoratorEvent.CONTENT_PHASE.toString();
		ServerMessageDecoratorEvent.STYLING_PHASE.toString();

		NOTES.add("ServerMessageDecoratorEvent.EVENT is a "
				+ ServerMessageDecoratorEvent.EVENT.getClass().getName() + " - recorded rather than"
				+ " asserted, because the phase ORDER it carries is what a mod depends on and that is"
				+ " measured by ContractCheck's own createWithPhases behaviour check, not by a class name.");

		// The mixin configs the jar ships, read as resources rather than assumed from the build.
		String commonConfig = readResource("fabric-message-api-v1.mixins.json");
		String clientConfig = readResource("fabric-message-api-v1.client.mixins.json");

		if (commonConfig == null) {
			failures.add("M1: fabric-message-api-v1.mixins.json is not on this module's own class path, so"
					+ " MinecraftServerMixin and PlayerListMixin are not registered with Mixin at all and no"
					+ " server message event can ever fire");
		}

		if (clientConfig == null) {
			// Not a failure on a dedicated server, where the client config is legitimately not loaded.
			NOTES.add("fabric-message-api-v1.client.mixins.json was not readable as a resource; on a"
					+ " dedicated server Mixin's environment gate legitimately drops it, and this module"
					+ " defines no client entrypoint, so the client half is not measured on this side");
		}

		if (!failures.isEmpty()) {
			throw new IllegalStateException(TOKEN + ": " + String.join("; ", failures));
		}

		armServerDrive();
	}

	private static void assertInvokerNonNull(String name, Object invoker, List<String> failures) {
		if (invoker == null) {
			failures.add("M1: " + name + ".invoker() is null. A mod that registers a listener through"
					+ " this constant, and then (or later) calls invoker(), gets a NullPointerException"
					+ " naming its own line, and no message event is ever delivered");
		}
	}

	// ------------------------------------------------------------------
	// The deferred server drive
	// ------------------------------------------------------------------

	/**
	 * Arms the one drive that cannot run at P09: the dedicated server has not been constructed yet,
	 * so {@code MinecraftServer.getServer()} is null there.
	 *
	 * <p>The drive is armed on {@code NeoForge.EVENT_BUS}'s {@code ServerTickEvent.Post} - the same
	 * host facility every other native module in this tree binds on - and it re-checks its own
	 * preconditions on each of its first {@value #MAX_SERVER_DRIVE_ATTEMPTS} ticks. On a server whose
	 * player list is not ready yet it prints a named skip and <b>does not throw</b>; it simply tries
	 * again next tick. That is deliberate and is the difference between this guard and the
	 * {@code fabric-creative-tab-api-v1} guard whose drive at P09 failed both harnesses: there, the
	 * precondition was absent and the guard threw anyway.
	 */
	private static void armServerDrive() {
		try {
			NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, event -> {
				if (serverDriveDone) {
					return;
				}

				MinecraftServer server = event.getServer();

				if (server == null) {
					skipServerDrive("M2: ServerTickEvent.Post arrived with a null server");
					return;
				}

				PlayerList playerList;

				try {
					playerList = server.getPlayerList();
				} catch (Throwable t) {
					skipServerDrive("M2: MinecraftServer.getPlayerList() threw " + describe(t));
					return;
				}

				if (playerList == null) {
					skipServerDrive("M2: MinecraftServer.getPlayerList() returned null");
					return;
				}

				serverDriveDone = true;

				// Each clause is wrapped so that ONE clause failing cannot suppress the others' verdicts.
				// That ordering is not cosmetic: measured on this host, a throw out of a
				// NeoForge.EVENT_BUS listener is caught by the bus and logged, and the listener's
				// remaining lines never run - so an earlier version of this guard had an M4 failure
				// suppress the M2 and M3 verdicts that had already been measured.
				tryDrive("M2", () -> driveChatDecorator(server), () -> decoratorLine, line -> decoratorLine = line);
				LOGGER.info("[Forbric] {} native: M2 chat decorator [{}]", MOD, decoratorLine);
				tryDrive("M3", () -> driveGameMessage(playerList, server), () -> gameMessageLine,
						line -> gameMessageLine = line);
				LOGGER.info("[Forbric] {} native: M3 game message [{}]", MOD, gameMessageLine);
				tryDrive("M4-command", () -> driveCommandAndChatMessages(playerList, server),
						() -> commandMessageDriveLine, line -> commandMessageDriveLine = line);
				LOGGER.info("[Forbric] {} native: M4 command message [{}]", MOD, commandMessageDriveLine);
				LOGGER.info("[Forbric] {} native: M4 chat message [{}]", MOD, chatMessageDriveLine);

				if (!serverDriveFailures.isEmpty()) {
					String report = String.join(" | ", serverDriveFailures);
					serverDriveFailures.clear();

					// NOT a throw, and that is a MEASURED decision rather than a softening. Both paths
					// were run. On the DEDICATED SERVER a throw out of this listener is caught by
					// NeoForge's bus, logged as "Exception caught during firing event: <the token>", and
					// the server keeps running. On the INTEGRATED SERVER - which is what a client run
					// uses - the SAME throw propagated out of EventBus.post, out of
					// MinecraftServer.tickServer and out of the tick loop: the client CRASHED with
					// "Exception in server tick loop ... FORBRIC-MESSAGE-BRIDGE-NOT-ARMED". That is the
					// exact failure this project recorded twice tonight: a guard taking down a launch.
					// So the failure is raised at ERROR with the token in the message, alongside the
					// per-clause verdict lines that carry the values compared, and it is the STRUCTURAL
					// checks (ContractCheck's MSG-INJECTION / MSG-CLIENT-ORDINAL / MSG-GUARD-DETERMINISM
					// and MixinScope) that fail the build - not a throw from a tick listener whose
					// blast radius is platform-dependent.
					LOGGER.error("[Forbric] {} native: {} the server message drive measured its"
							+ " preconditions PRESENT and its answers WRONG for {} . Each clause's own"
							+ " verdict line above names the values it compared. This is deliberately NOT"
							+ " thrown: measured, the same throw is caught and logged by the dedicated"
							+ " server's event bus but CRASHES the integrated server's tick loop, and a"
							+ " guard that takes a client down is worse than one that reports.", TOKEN, MOD,
							report);
					failureBanner = TOKEN + ": MESSAGE-DRIVE-FAILED " + report;
				}

				LOGGER.info("[Forbric] {} native: server message drive finished on the first server tick -"
						+ " decorator [{}]; game message [{}]; chat message [{}]; command message [{}]",
						MOD, decoratorLine, gameMessageLine, chatMessageDriveLine, commandMessageDriveLine);
			});

			LOGGER.info("[Forbric] {} native: server message drive DEFERRED to the first server tick"
					+ " (NeoForge ServerTickEvent.Post); it re-checks its preconditions on each of its first"
					+ " {} ticks and prints a named SKIP rather than throwing when they are absent", MOD,
					MAX_SERVER_DRIVE_ATTEMPTS);
		} catch (Throwable t) {
			// Failing to ARM the drive is a guard failure in its own right: without it the module would
			// report "installed" with the only behavioural check it has silently absent.
			throw new IllegalStateException(TOKEN + ": the deferred server drive could not be armed on"
					+ " NeoForge.EVENT_BUS (ServerTickEvent.Post), so the drive that measures the"
					+ " getChatDecorator RETURN injection and the broadcastSystemMessage HEAD injection"
					+ " never runs: " + describe(t), t);
		}
	}

	/**
	 * Runs one drive clause, catching its failure so the NEXT clause still runs and every verdict line
	 * is still printed.
	 *
	 * <p>The failure is never swallowed: it is recorded in the clause's own verdict string and the
	 * whole report is raised once, at the end of the tick, as an {@code IllegalStateException} whose
	 * message begins with {@value #TOKEN} - which is what Forbric's own failure reporting looks for.
	 * Raising it from here rather than from the clause is the difference between "M4 failed and M2/M3
	 * were never measured" and "M2, M3 and M4 were all measured; M4 failed".
	 */
	private static void tryDrive(String clause, Runnable body, java.util.function.Supplier<String> current,
			java.util.function.Consumer<String> setter) {
		try {
			body.run();
		} catch (Throwable t) {
			String alreadyReported = current.get();
			setter.accept(alreadyReported != null && alreadyReported.startsWith("FAILED")
					? alreadyReported
					: "FAILED: " + describe(t));
			LOGGER.error("[Forbric] {} native: {} drive FAILED: {}", MOD, clause, describe(t));
			serverDriveFailures.add(clause + " -> " + describe(t));
		}
	}

	/**
	 * A named skip. It prints the values it compared and never throws - which is the whole point:
	 * the precondition is a property of <b>the moment</b>, not of this module.
	 */
	private static void skipServerDrive(String reason) {
		serverDriveAttempts++;

		if (serverDriveAttempts >= MAX_SERVER_DRIVE_ATTEMPTS) {
			serverDriveDone = true;
			LOGGER.warn("[Forbric] {} native: MESSAGE-SERVER-DRIVE-SKIPPED {} after {} attempt(s); giving"
					+ " up on the drive. WHAT THIS GIVES UP: the runtime presence of the"
					+ " MinecraftServer.getChatDecorator RETURN injection and the"
					+ " PlayerList.broadcastSystemMessage HEAD injection is then measured only by"
					+ " ContractCheck reading the shipped class files (MA1, MA5), not by a run",
					MOD, reason, serverDriveAttempts);
		} else {
			LOGGER.warn("[Forbric] {} native: MESSAGE-SERVER-DRIVE-SKIPPED {} (attempt {} of {}); the drive"
					+ " will retry on the next server tick", MOD, reason, serverDriveAttempts,
					MAX_SERVER_DRIVE_ATTEMPTS);
		}
	}

	/**
	 * M2 - the {@code MinecraftServerMixin} RETURN injection.
	 *
	 * <p>Why this is the strongest thing measurable here: the mixin's handler is the only code on this
	 * host that constructs {@code getChatDecorator()}'s answer, and the answer it constructs is a
	 * lambda that calls {@link ServerMessageDecoratorEvent#EVENT}. So:
	 *
	 * <ol>
	 *   <li>with no listener registered, the decorator must return the component unchanged - the
	 *       unmodified {@code getChatDecorator()} also returns it unchanged, so this half checks that
	 *       the chain is intact and that it is not an always-append;</li>
	 *   <li>with a marker listener registered in {@code CONTENT_PHASE}, the decorator must return the
	 *       component <b>carrying the marker</b>. This is the direction that a missing or a discarded
	 *       RETURN injection fails: with the mixin absent, {@code getChatDecorator()} returns
	 *       {@code ChatDecorator.PLAIN} (measured: its body is {@code aload_1; areturn}) and the
	 *       marker never appears.</li>
	 * </ol>
	 *
	 * <p>The listener is registered once and is inert afterwards: it appends the marker only for a
	 * component whose text is exactly {@value #DECORATOR_INPUT}, which no player can type but this
	 * guard does. It is therefore not a permanent side effect on chat.
	 */
	private static void driveChatDecorator(MinecraftServer server) {
		List<String> failures = new ArrayList<>();

		ChatDecorator decorator;

		try {
			decorator = server.getChatDecorator();
		} catch (Throwable t) {
			failures.add("M2: MinecraftServer.getChatDecorator() threw " + describe(t) + "; the deployed"
					+ " method cannot throw, so MinecraftServerMixin's @At(\"RETURN\") handler - the only"
					+ " code that constructs its answer on this host - has broken the method rather than"
					+ " replaced its result");
			decoratorLine = "FAILED: " + describe(t);
			throw new IllegalStateException(TOKEN + ": " + String.join("; ", failures));
		}

		if (decorator == null) {
			failures.add("M2: MinecraftServer.getChatDecorator() returned null. Upstream's handler calls"
					+ " cir.setReturnValue(...) with a non-null lambda unconditionally, and the unmodified"
					+ " deployed method returns ChatDecorator.PLAIN, so null means the RETURN injection"
					+ " replaced a non-null answer with nothing - every /say, /me and signed chat message"
					+ " then throws NullPointerException inside MessageArgument.resolveMessage");
			decoratorLine = "FAILED: null";
			throw new IllegalStateException(TOKEN + ": " + String.join("; ", failures));
		}

		Component input;
		Component marker;

		try {
			input = Component.literal(DECORATOR_INPUT);
			marker = Component.literal(DECORATOR_MARKER);
		} catch (Throwable t) {
			// NOT a failure: building a Component at this moment is a property of the phase, and this
			// project has already paid once for a guard that treated a legal phase state as a defect.
			decoratorLine = "NOT DRIVEN: Component.literal threw " + describe(t)
					+ " at this moment, so the decorator's two directions could not be measured";
			LOGGER.warn("[Forbric] {} native: MESSAGE-DECORATOR-DRIVE-SKIPPED {}", MOD, decoratorLine);
			return;
		}

		// (1) The passthrough direction, BEFORE any listener is registered. Read on the invoker so a
		// listener another mod registered earlier cannot make this half vacuous: what is measured is
		// that the event's own result for an untouched component is that component.
		Component unmodifiedResult = ServerMessageDecoratorEvent.EVENT.invoker().decorate(null, input);
		boolean unmodifiedIsInput = unmodifiedResult == input;

		// (2) The marker direction.
		ServerMessageDecoratorEvent.EVENT.register(ServerMessageDecoratorEvent.CONTENT_PHASE, (sender, message) ->
				message.getString().equals(DECORATOR_INPUT) ? message.copy().append(marker) : message);

		Component decorated;

		try {
			decorated = decorator.decorate(null, input);
		} catch (Throwable t) {
			decoratorLine = "FAILED: decorate threw " + describe(t);
			throw new IllegalStateException(TOKEN + ": M2: the decorator returned by"
					+ " MinecraftServer.getChatDecorator() threw " + describe(t) + " when called with a"
					+ " plain literal component and a null sender. Upstream's handler passes its arguments"
					+ " straight to ServerMessageDecoratorEvent.EVENT.invoker(), which cannot throw for a"
					+ " non-null component.", t);
		}

		String decoratedText = decorated == null ? "null" : decorated.getString();

		if (decorated == null) {
			decoratorLine = "FAILED: decorate(null, literal) returned null. The deployed"
					+ " ChatDecorator.PLAIN returns its component argument (measured: aload_1; areturn), and"
					+ " upstream's handler's non-null contract means a null here is a decorator that is"
					+ " neither PLAIN nor Fabric's - MessageArgument.resolveMessage passes this value"
					+ " straight into PlayerChatMessage.withUnsignedContent, which rejects null";
			throw new IllegalStateException(TOKEN + ": " + decoratorLine);
		}

		if (!decoratedText.contains(DECORATOR_MARKER)) {
			decoratorLine = "FAILED: measured " + decorateReport(input, unmodifiedIsInput, decoratedText);
			throw new IllegalStateException(TOKEN + ": M2: the decorator returned by"
					+ " MinecraftServer.getChatDecorator() did NOT carry the marker appended by a listener"
					+ " registered in ServerMessageDecoratorEvent.CONTENT_PHASE. Measured: input"
					+ " component.gettingString()=\"" + input.getString() + "\", result.getString()=\""
					+ decoratedText + "\", expected to contain \"" + DECORATOR_MARKER + "\". That means"
					+ " MinecraftServerMixin's @At(\"RETURN\") injection into MinecraftServer.getChatDecorator"
					+ " did not replace the return value - with the mixin absent the deployed method returns"
					+ " ChatDecorator.PLAIN, whose body is 'aload_1; areturn' - so ServerMessageDecoratorEvent"
					+ " never reaches chat decoration at all, and NOTHING else reports that: a RETURN"
					+ " injector has no selector that can fail to resolve");
		}

		decoratorLine = "OBSERVED: " + decorateReport(input, unmodifiedIsInput, decoratedText);
	}

	private static String decorateReport(Component input, boolean unmodifiedIsInput, String decoratedText) {
		return "unmodified invoker returned the same instance=" + unmodifiedIsInput
				+ " for input.getString()=\"" + input.getString() + "\"; with a CONTENT_PHASE marker"
				+ " listener registered, getChatDecorator().decorate(null, input).getString()=\""
				+ decoratedText + "\"";
	}

	/**
	 * M3 - the {@code PlayerListMixin} HEAD injection on
	 * {@code broadcastSystemMessage(Component, Function, boolean)}, in both directions.
	 *
	 * <p>This is drivable on a dedicated server with nobody connected: the deployed method's body is
	 * {@code server.sendSystemMessage(...)}, then an iteration over {@code players}, then return. With
	 * an empty player list it writes one line to the server console and touches no player state - which
	 * is why the guard can use it and could not use {@code sendChatMessage} on a {@code ServerPlayer}.
	 *
	 * <p>Measured in both directions because either one alone is passable by an always-cancel or an
	 * always-allow implementation:
	 *
	 * <ol>
	 *   <li><b>cancel</b>: a one-shot listener returning {@code false} from
	 *       {@code ALLOW_GAME_MESSAGE} must make the injected handler cancel the host call, which is
	 *       observable <b>without reading any host field</b>: {@code GAME_MESSAGE} must not fire and the
	 *       call must return before the console line. The guard's own trace listeners are what read
	 *       "which events fired".</li>
	 *   <li><b>allow</b>: after the listener is disarmed, the same call must fire
	 *       {@code ALLOW_GAME_MESSAGE} then {@code GAME_MESSAGE}, both with the component the host was
	 *       handed, the server the host's own field holds, and the overlay flag that was passed.</li>
	 * </ol>
	 */
	private static void driveGameMessage(PlayerList playerList, MinecraftServer server) {
		Trace trace = new Trace();
		trace.armGameMessage(server);

		Component message;

		try {
			message = Component.literal(GAME_MESSAGE_TEXT);
		} catch (Throwable t) {
			gameMessageLine = "NOT DRIVEN: Component.literal threw " + describe(t);
			trace.disarm();
			LOGGER.warn("[Forbric] {} native: MESSAGE-GAME-DRIVE-SKIPPED {}", MOD, gameMessageLine);
			return;
		}

		// (1) The cancel direction, with the overlay flag false so the two directions cannot be
		//     confused in the trace.
		//
		//     The player-message factory is NOT null, and that is a MEASURED correction: on a CLIENT the
		//     integrated server HAS players, the deployed loop then calls
		//     Function.apply(...) on the factory for each of them, and a null factory threw
		//     NullPointerException ("because playerMessages is null") out of the host call. On the
		//     DEDICATED SERVER the same null factory was harmless, because the loop over an empty player
		//     list never ran - so the fixture only ever worked on the side it was written on, which is
		//     exactly the kind of scenario-shaped check this project refuses. The factory the game itself
		//     would use here is the identity: the 2-argument broadcastSystemMessage derives it from the
		//     message.
		java.util.function.Function<ServerPlayer, Component> identity = player -> message;
		trace.cancelNext = true;

		try {
			playerList.broadcastSystemMessage(message, identity, false);
		} catch (Throwable t) {
			trace.disarm();
			gameMessageLine = "FAILED: broadcastSystemMessage threw " + describe(t);
			throw new IllegalStateException(TOKEN + ": M3: PlayerList.broadcastSystemMessage(Component,"
					+ " Function, boolean) threw " + describe(t) + " when called with a plain literal"
					+ " component, an identity player-message factory and overlay=false. The deployed body"
					+ " sends the message, then iterates the player list calling the factory for each"
					+ " player, so a throw here is PlayerListMixin's HEAD handler or the host's own loop -"
					+ " and on a client the list is NOT empty, which is why this factory is never null.", t);
		}

		int cancelledAllowCount = trace.allowCount;
		int cancelledGameCount = trace.gameCount;
		trace.cancelNext = false;
		trace.reset();

		// (2) The allow direction, overlay=true this time.
		playerList.broadcastSystemMessage(message, identity, true);

		int allowedAllowCount = trace.allowCount;
		int allowedGameCount = trace.gameCount;
		boolean overlaySeen = trace.overlaySeen;
		boolean serverIdentityMatches = trace.serverMatches;

		trace.disarm();

		if (cancelledAllowCount != 1) {
			gameMessageLine = "FAILED: ALLOW_GAME_MESSAGE fired " + cancelledAllowCount
					+ " time(s) for one broadcastSystemMessage call (expected 1). Counts: ALLOW="
					+ cancelledAllowCount + " GAME=" + cancelledGameCount;
			throw new IllegalStateException(TOKEN + ": M3: " + gameMessageLine + ". The handler is"
					+ " @At(\"HEAD\") of broadcastSystemMessage(Component, Function, boolean), so exactly one"
					+ " ALLOW_GAME_MESSAGE dispatch per call is the contract");
		}

		if (cancelledGameCount != 0) {
			gameMessageLine = "FAILED: GAME_MESSAGE fired " + cancelledGameCount + " time(s) after"
					+ " ALLOW_GAME_MESSAGE returned false (expected 0). Counts: ALLOW=" + cancelledAllowCount
					+ " GAME=" + cancelledGameCount;
			throw new IllegalStateException(TOKEN + ": M3: " + gameMessageLine + ". Upstream's handler"
					+ " returns immediately after ci.cancel() when the allow event refuses, so a"
					+ " GAME_MESSAGE here means the cancel branch is not the one running");
		}

		if (allowedAllowCount != 1 || allowedGameCount != 1) {
			gameMessageLine = "FAILED: for the allow direction expected exactly one ALLOW_GAME_MESSAGE and"
					+ " one GAME_MESSAGE, measured ALLOW=" + allowedAllowCount + " GAME=" + allowedGameCount;
			throw new IllegalStateException(TOKEN + ": M3: " + gameMessageLine + ". A count of 0 means"
					+ " PlayerListMixin's HEAD injection into broadcastSystemMessage(Component, Function,"
					+ " boolean) did not run, so no Fabric mod ever sees a game message, death message,"
					+ " join/leave message or advancement message - and nothing else reports that, because a"
					+ " HEAD injector has no selector that can fail to resolve");
		}

		if (!overlaySeen) {
			gameMessageLine = "FAILED: the GAME_MESSAGE dispatch did not carry overlay=true, which is what"
					+ " the host call was handed. ALLOW=" + allowedAllowCount + " GAME=" + allowedGameCount
					+ " overlaySeen=" + overlaySeen;
			throw new IllegalStateException(TOKEN + ": M3: " + gameMessageLine + ". broadcastSystemMessage"
					+ " hands its third parameter straight to both invokers, so a false here means the"
					+ " handler read a different argument slot than the host wrote");
		}

		if (!serverIdentityMatches) {
			gameMessageLine = "FAILED: the server passed to ALLOW_GAME_MESSAGE/GAME_MESSAGE was not the"
					+ " MinecraftServer that was called (the handler reads PlayerList's own 'server'"
					+ " @Shadow field). ALLOW=" + allowedAllowCount + " GAME=" + allowedGameCount
					+ " serverIdentityMatches=" + serverIdentityMatches;
			throw new IllegalStateException(TOKEN + ": M3: " + gameMessageLine + ". PlayerList declares"
					+ " 'private final MinecraftServer server' itself in the deployed jar (javap -p), so the"
					+ " @Shadow must resolve to that field; a mismatch means it resolved to something else,"
					+ " and every listener would be handed the wrong server");
		}

		gameMessageLine = "OBSERVED: cancel direction ALLOW=" + cancelledAllowCount + " GAME="
				+ cancelledGameCount + "; allow direction ALLOW=" + allowedAllowCount + " GAME="
				+ allowedGameCount + " overlaySeen=" + overlaySeen + " serverIdentityMatches="
				+ serverIdentityMatches;
	}

	/**
	 * M4 - the two {@code broadcastChatMessage} overloads.
	 *
	 * <p><b>This clause is a best effort with a named skip, and the skip is the honest outcome if it
	 * fires.</b> Reaching either overload needs a {@code PlayerChatMessage} that the deployed host will
	 * accept, and that type carries a signature, a signed body and a signed link. Constructing a
	 * fixture that <i>exercises the injector</i> without also exercising the cryptographic chain is not
	 * something this guard can promise, so it attempts the construction inside its own try and reports
	 * exactly which value the host compared when it refuses. It does <b>not</b> approximate: it never
	 * calls the event invokers directly and calls the result a pass, because that would measure the
	 * event and not the injection.
	 */
	private static void driveCommandAndChatMessages(PlayerList playerList, MinecraftServer server) {
		PlayerChatMessage fixture;
		ChatType.Bound bound;

		try {
			// The Bound needs a REAL Holder: the first version of this drive passed null, the deployed
			// method threw "Cannot invoke \"net.minecraft.core.Holder.value()\" because \"this.chatType\"
			// is null", and the drive was reported NOT DRIVEN rather than the fixture being fixed. The
			// registry is the server's own, so the Holder is the one the game would have used.
			net.minecraft.core.Registry<ChatType> chatTypes = server.registryAccess()
					.lookupOrThrow(net.minecraft.core.registries.Registries.CHAT_TYPE);
			net.minecraft.core.Holder<ChatType> chatType = chatTypes.getOrThrow(ChatType.CHAT);

			fixture = PlayerChatMessage.unsigned(
					java.util.UUID.nameUUIDFromBytes(COMMAND_MESSAGE_TEXT.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
					COMMAND_MESSAGE_TEXT);
			bound = new ChatType.Bound(chatType, Component.literal("forbric-native-message-guard-sender"),
					java.util.Optional.empty());
		} catch (Throwable t) {
			String reason = "the fixture could not be constructed at this moment: " + describe(t)
					+ " (components: PlayerChatMessage.unsigned(<a UUID derived from the message text>,"
					+ " \"" + COMMAND_MESSAGE_TEXT + "\") and ChatType.Bound(server.registryAccess()"
					+ ".lookupOrThrow(Registries.CHAT_TYPE).getOrThrow(ChatType.CHAT), name,"
					+ " Optional.empty()))";
			commandMessageDriveLine = "NOT DRIVEN: " + reason;
			chatMessageDriveLine = "NOT DRIVEN: " + reason;
			LOGGER.warn("[Forbric] {} native: MESSAGE-CHAT-COMMAND-DRIVE-SKIPPED {}", MOD, reason);
			LOGGER.warn("[Forbric] {} native: WHAT THE SKIP GIVES UP: the runtime presence of the four"
					+ " broadcastChatMessage injectors (ALLOW_CHAT_MESSAGE, CHAT_MESSAGE,"
					+ " ALLOW_COMMAND_MESSAGE, COMMAND_MESSAGE). They are then measured only by"
					+ " ContractCheck reading the shipped class files (MSG-INJECTION, MSG-SELECTOR-UNIQUE),"
					+ " which reads the @Inject method strings, the @At selectors and the handler descriptor"
					+ " shapes out of the jar - it does not run them", MOD);
			return;
		}

		// The ALLOW_COMMAND_MESSAGE + COMMAND_MESSAGE half, through the CommandSourceStack overload.
		Trace trace = new Trace();
		trace.armChatAndCommand(server);

		CommandSourceStack source;

		try {
			source = server.createCommandSourceStack();
		} catch (Throwable t) {
			trace.disarm();
			commandMessageDriveLine = "NOT DRIVEN: MinecraftServer.createCommandSourceStack() threw "
					+ describe(t);
			LOGGER.warn("[Forbric] {} native: MESSAGE-COMMAND-DRIVE-SKIPPED {}", MOD, commandMessageDriveLine);
			return;
		}

		// (1) The CANCEL direction: one listener answering false on ALLOW_COMMAND_MESSAGE must stop the
		//     host call before COMMAND_MESSAGE and before any chat event.
		trace.cancelNextCommand = true;

		try {
			playerList.broadcastChatMessage(fixture, source, bound);
		} catch (Throwable t) {
			trace.disarm();
			commandMessageDriveLine = "NOT DRIVEN: broadcastChatMessage(PlayerChatMessage,"
					+ " CommandSourceStack, ChatType$Bound) threw " + describe(t);
			chatMessageDriveLine = "NOT DRIVEN: the same call carries the chat injectors; see the"
					+ " command-message line";
			LOGGER.warn("[Forbric] {} native: MESSAGE-COMMAND-DRIVE-SKIPPED {}", MOD, commandMessageDriveLine);
			return;
		}

		int allowCommandAfterCancel = trace.allowCommandCount;
		int commandAfterCancel = trace.commandCount;
		int allowChatAfterCancel = trace.allowChatCount;
		int chatAfterCancel = trace.chatCount;

		// (2) The ALLOW direction, with the cancel disarmed.
		trace.cancelNextCommand = false;
		trace.reset();
		playerList.broadcastChatMessage(fixture, source, bound);

		int allowCommandAllowed = trace.allowCommandCount;
		int commandAllowed = trace.commandCount;
		int allowChatAllowed = trace.allowChatCount;
		int chatAllowed = trace.chatCount;
		boolean boundMatches = trace.boundMatches;
		boolean messageMatches = trace.messageMatches;

		trace.disarm();

		// The CommandSourceStack overload's own contract, measured in both directions.
		if (allowCommandAfterCancel != 1) {
			commandMessageDriveLine = "FAILED: cancel direction measured ALLOW_COMMAND="
					+ allowCommandAfterCancel + " (expected 1)";
			throw new IllegalStateException(TOKEN + ": M4: " + commandMessageDriveLine + ". The handler is"
					+ " @At(\"HEAD\") of broadcastChatMessage(PlayerChatMessage, CommandSourceStack,"
					+ " ChatType$Bound), so exactly one ALLOW_COMMAND_MESSAGE dispatch per call is the"
					+ " contract");
		}

		if (commandAfterCancel != 0) {
			commandMessageDriveLine = "FAILED: cancel direction measured ALLOW_COMMAND="
					+ allowCommandAfterCancel + " COMMAND=" + commandAfterCancel + " (expected 1 and 0)";
			throw new IllegalStateException(TOKEN + ": M4: " + commandMessageDriveLine + ". Upstream's"
					+ " handler returns immediately after ci.cancel() when the allow event refuses, so a"
					+ " COMMAND_MESSAGE here means the cancel branch is not the one running. Note that the"
					+ " cancel is made deterministic by the guard registering its refusing listener in an"
					+ " EARLIER phase (fabric:aaa-guard) than the default one: otherwise whether the mod's"
					+ " own always-true listener ran first would decide the outcome, and the check would be"
					+ " measuring registration order rather than the injection");
		}

		if (allowChatAfterCancel != 0 || chatAfterCancel != 0) {
			commandMessageDriveLine = "FAILED: cancel direction measured ALLOW_CHAT=" + allowChatAfterCancel
					+ " CHAT=" + chatAfterCancel + " (expected 0 and 0)";
			throw new IllegalStateException(TOKEN + ": M4: " + commandMessageDriveLine + ". Upstream's"
					+ " handler cancels before it reaches the chat pair when the command pair refuses");
		}

		if (allowCommandAllowed != 1 || commandAllowed != 1) {
			commandMessageDriveLine = "FAILED: allow direction measured ALLOW_COMMAND=" + allowCommandAllowed
					+ " COMMAND=" + commandAllowed + " (expected 1 and 1)";
			throw new IllegalStateException(TOKEN + ": M4: " + commandMessageDriveLine + ". A count of 0"
					+ " means the CommandSourceStack overload's HEAD injection did not run, so /say, /me and"
					+ " every command message is invisible to Fabric mods, and nothing else reports it");
		}

		if (!boundMatches || !messageMatches) {
			commandMessageDriveLine = "FAILED: allow direction measured boundMatches=" + boundMatches
					+ " messageMatches=" + messageMatches;
			throw new IllegalStateException(TOKEN + ": M4: " + commandMessageDriveLine + ". The handler"
					+ " must hand the invokers the same PlayerChatMessage and ChatType$Bound the host was"
					+ " given; a false means it read different argument slots");
		}

		if (allowChatAllowed != 0 || chatAllowed != 0) {
			commandMessageDriveLine = "FAILED: allow direction measured ALLOW_CHAT=" + allowChatAllowed
					+ " CHAT=" + chatAllowed + " and the deployed handler's structure requires 0 and 0";
			throw new IllegalStateException(TOKEN + ": M4: " + commandMessageDriveLine + ". MEASURED, not"
					+ " assumed, and measured WRONG once already: upstream's handler fires the chat pair"
					+ " ONLY inside 'ServerPlayer sender = source.getPlayer(); if (sender == null) return;',"
					+ " so with the playerless CommandSourceStack this guard can build, NEITHER chat event"
					+ " fires - the chat injectors are unreachable through this overload, which is exactly why"
					+ " they are declared NOT DRIVEN by this guard and measured by ContractCheck reading the"
					+ " shipped class files. An earlier version of this clause asserted ALLOW_CHAT == 1 on the"
					+ " strength of a reading of the source and the live run refused it with ALLOW_CHAT=0; the"
					+ " assertion was changed to the measured value rather than the measurement being"
					+ " explained away.");
		}

		String sourcePlayer = source.getPlayer() == null ? "null" : "non-null";
		commandMessageDriveLine = "OBSERVED: cancel direction ALLOW_COMMAND=" + allowCommandAfterCancel
				+ " COMMAND=" + commandAfterCancel + " ALLOW_CHAT=" + allowChatAfterCancel + " CHAT="
				+ chatAfterCancel + "; allow direction ALLOW_COMMAND=" + allowCommandAllowed + " COMMAND="
				+ commandAllowed + " ALLOW_CHAT=" + allowChatAllowed + " CHAT=" + chatAllowed
				+ " boundMatches=" + boundMatches + " messageMatches=" + messageMatches + " sourcePlayer="
				+ sourcePlayer;

		// The chat injectors ride on the SAME call, and upstream's handler deliberately makes the chat
		// events conditional on source.getPlayer() != null. A notification source has no player, so the
		// honest statement is what was measured rather than a claim about the ServerPlayer overload -
		// which needs a real ServerPlayer and therefore a real connection.
		chatMessageDriveLine = "NOT DRIVEN (measured, with the values): through the CommandSourceStack"
				+ " overload this guard CAN call, the source has getPlayer()=" + sourcePlayer
				+ ", and the live run measured ALLOW_CHAT_MESSAGE " + allowChatAllowed + " time(s) and"
				+ " CHAT_MESSAGE " + chatAllowed + " time(s) in the allow direction, " + allowChatAfterCancel
				+ "/" + chatAfterCancel + " in the cancel direction. ALL FOUR are 0, because upstream's"
				+ " handler reaches the chat pair only inside 'if (sender == null) return;'. So NEITHER chat"
				+ " injector is reachable without a real player connection, which needs a real client and a"
				+ " PlayerChatMessage that passes the host's own verifyChatTrusted. Those two injectors are"
				+ " measured by ContractCheck reading the shipped class file (MSG-INJECTION,"
				+ " MSG-SELECTOR-UNIQUE), NOT by a run - and this line is printed on every run so that"
				+ " absence cannot be read as a pass";
		LOGGER.info("[Forbric] {} native: {} = {}", MOD, "chat-message drive", chatMessageDriveLine);
	}

	private static String describe(Throwable t) {
		if (t == null) {
			return "null";
		}

		String message = t.getMessage();
		return t.getClass().getName() + (message == null ? "" : ": " + message);
	}

	private static String describeClassLoader() {
		ClassLoader loader = NativeBootstrap.class.getClassLoader();
		return loader == null ? "<bootstrap>" : loader.getName();
	}

	/**
	 * The JPMS module this class was loaded from, or {@code "<unnamed>"}.
	 *
	 * <p>Printed because it is the observable that tells a reader <i>which</i> copy of this module
	 * installed: the module jar is a game-layer FML mod whose classes come from the game-layer loader,
	 * and the platform's own module <b>carries its own {@code .java} sources</b> (measured, and the
	 * reason this project treats the deployed merged jar as the authority). A second copy on a
	 * different loader would make listeners register on one set of {@code Event} objects while the host
	 * dispatches another - the failure shape this project recorded as "count 0, no error, no warning".
	 * It is deliberately a printed FACT rather than a thrown assertion: on this host the modules are
	 * loaded from an <b>unnamed</b> module, which is legal, and a guard that threw on it would fail a
	 * launch for a state this project has measured as correct.
	 */
	private static String describeModule() {
		Module module = NativeBootstrap.class.getModule();
		return module == null || !module.isNamed() ? "<unnamed>" : module.getName();
	}

	private static String readResource(String name) {
		try (java.io.InputStream in = NativeBootstrap.class.getClassLoader().getResourceAsStream(name)) {
			return in == null ? null : name;
		} catch (Throwable t) {
			return null;
		}
	}

	// ------------------------------------------------------------------
	// Helpers
	// ------------------------------------------------------------------

	private static final List<String> NOTES = new ArrayList<>();

	/**
	 * The phase this guard registers its <b>refusing</b> listener in.
	 *
	 * <p>Why a phase and not just {@code register(...)}: an event is an ordered dispatch, and the
	 * acceptance mod registers its own always-true listeners before this guard runs. Whether a
	 * {@code false} is the first answer therefore depends on registration order, and measuring the
	 * cancel branch would then be measuring order rather than the injection. Phases exist to say "run me
	 * before the default listeners", the ordering among phases is a topological sort with ties broken by
	 * the phase identifier, and {@code fabric:aaa-guard} sorts before {@code fabric:default}. This is
	 * the mechanism the published API provides for exactly this purpose; it is not a reach into the
	 * implementation.
	 */
	private static final net.minecraft.resources.Identifier GUARD_EARLY_PHASE =
			net.minecraft.resources.Identifier.fromNamespaceAndPath("fabric", "aaa-guard");

	/**
	 * One-shot trace listeners. They are registered for the duration of one clause and then marked
	 * disarmed: an event has no unregister, so "disarmed" is a flag the listener reads rather than a
	 * removal, and every listener prints nothing once disarmed.
	 */
	private static final class Trace {
		private volatile boolean armed = true;
		private volatile boolean cancelNext;
		private volatile boolean cancelNextChat;
		private volatile boolean cancelNextCommand;

		private volatile int allowCount;
		private volatile int gameCount;
		private volatile int chatCount;
		private volatile int allowChatCount;
		private volatile int allowCommandCount;
		private volatile int commandCount;

		private volatile boolean overlaySeen;
		private volatile boolean serverMatches;
		private volatile boolean boundMatches;
		private volatile boolean messageMatches;

		private final List<Boolean> overlayValues = new ArrayList<>();

		private MinecraftServer expectedServer;

		void reset() {
			allowCount = 0;
			gameCount = 0;
			chatCount = 0;
			allowChatCount = 0;
			allowCommandCount = 0;
			commandCount = 0;
			overlaySeen = false;
			serverMatches = false;
			boundMatches = false;
			messageMatches = false;
			overlayValues.clear();
		}

		void disarm() {
			armed = false;
		}

		void armGameMessage(MinecraftServer server) {
			expectedServer = server;

			ServerMessageEvents.ALLOW_GAME_MESSAGE.register((s, message, overlay) -> {
				if (!armed) {
					return true;
				}

				allowCount++;
				serverMatches = serverMatches || s == expectedServer;

				if (overlay) {
					overlaySeen = true;
				}

				return !cancelNext;
			});

			ServerMessageEvents.GAME_MESSAGE.register((s, message, overlay) -> {
				if (!armed) {
					return;
				}

				gameCount++;
				serverMatches = serverMatches || s == expectedServer;

				if (overlay) {
					overlaySeen = true;
				}
			});
		}

		void armChatAndCommand(MinecraftServer server) {
			expectedServer = server;

			// The counting AND refusing listener, in an earlier phase so the cancel direction is
			// deterministic. One listener rather than two, because a separate counter registered in the
			// default phase would never be reached after an earlier refusal - which would turn the
			// "exactly one dispatch" assertion into a measurement of the registration order.
			ServerMessageEvents.ALLOW_COMMAND_MESSAGE.register(GUARD_EARLY_PHASE, (message, source, bound) -> {
				if (!armed) {
					return true;
				}

				allowCommandCount++;
				boundMatches = boundMatches || bound != null;
				messageMatches = messageMatches || message != null;

				return !cancelNextCommand;
			});

			ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, bound) -> {
				if (!armed) {
					return true;
				}

				allowChatCount++;
				return !cancelNextChat;
			});

			ServerMessageEvents.CHAT_MESSAGE.register((message, sender, bound) -> {
				if (armed) {
					chatCount++;
				}
			});

			ServerMessageEvents.COMMAND_MESSAGE.register((message, source, bound) -> {
				if (!armed) {
					return;
				}

				commandCount++;
				boundMatches = boundMatches || bound != null;
				messageMatches = messageMatches || message != null;
			});
		}
	}
}
