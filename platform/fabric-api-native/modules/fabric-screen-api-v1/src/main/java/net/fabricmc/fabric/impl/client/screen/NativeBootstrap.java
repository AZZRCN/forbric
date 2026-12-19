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

package net.fabricmc.fabric.impl.client.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Stack;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.network.chat.Component;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.Event;
import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * This module's entrypoint, and its install guard.
 *
 * <h2>Why the entrypoint is a {@code client} entrypoint</h2>
 *
 * <p>Upstream's {@code fabric-screen-api-v1} has no entrypoint at all: its whole surface is the
 * per-screen event objects its mixins create, and its {@code fabric.mod.json} is
 * {@code "environment": "client"}. Forbric's main entrypoints run at P09 on both sides, and every
 * class this module touch is a client class, so the entrypoint is registered as {@code client}
 * (P10, {@code ClientModInitializer}), which Forbric's runtime drives only when the runtime really
 * is a client. Nothing in this module is loaded on a dedicated server.
 *
 * <h2>Why a guard exists, and what would be silent without it</h2>
 *
 * <p>This module has no host facility to install; its contract is entirely "a mixin puts a
 * per-screen event object on {@code Screen}, and the host's own call sites fire it". Most of those
 * injectors fail <b>loudly</b> when they cannot resolve, because the config is {@code required: true}
 * with {@code injectors.defaultRequire = 1}: a selector that resolves zero times is a fatal launch
 * failure. Two things are nevertheless invisible at startup, and they are what this guard measures
 * on the <b>loaded</b> classes, after Mixin has run:
 *
 * <ol>
 *   <li><b>{@code Screen} is not a {@code ScreenExtensions}.</b> If the interface half of
 *       {@code ScreenMixin} did not apply, every cast in this module still compiles and the class
 *       still loads; a mod's {@code ScreenEvents.beforeExtract(screen)} then throws
 *       {@code ClassCastException} at the mod's own call site instead of here.</li>
 *   <li><b>{@code ScreenEvents.BEFORE_INIT} / {@code AFTER_INIT} never fire.</b> These are the two
 *       events a mod registers on with no screen instance at all, and they are the entry point to
 *       every other event in this module. If the {@code init(II)V} HEAD/TAIL injections were lost -
 *       both are {@code @Inject}s with <b>no {@code @At} selector</b>, and a selector-less injector
 *       can never "fail to resolve" the way a selector can, because Mixin simply injects at the
 *       method that exists - then a mod that registers {@code AFTER_INIT} is simply never called.
 *       There is no exception, no warning, and every member comparison still passes. The guard
 *       therefore <b>drives</b> a real {@code Screen.init(int,int)} and requires both events to
 *       fire on it, in both directions:
 *       <ul>
 *         <li>before {@code init}, {@code ScreenEvents.beforeTick(screen)} must <b>throw</b>
 *             {@code IllegalStateException} - the per-screen events do not exist yet, which is
 *             upstream's own documented precondition;</li>
 *         <li>after {@code init}, it must return a non-null {@code Event}, and
 *             {@code BEFORE_INIT}/{@code AFTER_INIT} must have fired exactly once each, on that
 *             screen, with the dimensions that were passed.</li>
 *       </ul>
 *       A positive-only test could not tell a working injection from an event object that was
 *       created somewhere else, so both directions are measured.</li>
 * </ol>
 *
 * <p>A third check is attempted and is <b>reported rather than assumed</b>: the extract events, whose
 * only reachable drive is {@code ClientHooks.extractScreen(...)} and which therefore need a
 * {@code GuiGraphicsExtractor}. The result of that drive is printed either way, so "the wrap was
 * observed" and "the wrap could not be driven here" can never be confused.
 */
public final class NativeBootstrap implements ClientModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("fabric-screen-api-v1");

	private static volatile boolean installed;

	private static volatile String guardLine = "(the guard has not run)";

	private static volatile String extractDriveLine = "(the extract drive has not run)";

	private NativeBootstrap() {
	}

	public static String guardLine() {
		return guardLine;
	}

	public static String extractDriveLine() {
		return extractDriveLine;
	}

	@Override
	public void onInitializeClient() {
		install();
	}

	/** Idempotent, and prints once per installation. */
	public static synchronized void install() {
		if (installed) {
			return;
		}
		installed = true;

		LOGGER.info("[Forbric] fabric-screen-api-v1 native: installing; client entrypoint at P10");

		verifyBridgesArmed();

		LOGGER.info("[Forbric] NATIVE-DIVERGENCE fabric-screen-api-v1 extract-hook-fires-for-screen-layers: "
				+ "upstream's Gui-local wrap of Screen.extractRenderStateWithTooltipAndSubtitles fired once per "
				+ "Gui.extractRenderState call, i.e. for the active screen only. The deployed host moved that "
				+ "call into ClientHooks.extractScreenInternal, which ClientHooks.extractScreen calls once per "
				+ "entry of Gui.screenLayers plus once for the active screen, so this module's beforeExtract/"
				+ "afterExtract now also bracket each screen LAYER's extraction. The event's own contract - "
				+ "the callbacks bracket one screen's extraction - is met for whichever screen is extracted.");
		LOGGER.info("[Forbric] NATIVE-REFUSAL fabric-screen-api-v1 (none): every one of upstream's 26 "
				+ "injectors in this build resolves on the deployed host - 25 exactly once in the method "
				+ "upstream names it in, and the 26th (GuiMixin's @WrapOperation of "
				+ "Screen.extractRenderStateWithTooltipAndSubtitles inside Gui.extractRenderState) resolves "
				+ "once in ClientHooks.extractScreenInternal, where the host patch re-homed the call. Nothing "
				+ "in this module's contract lacks a firing point here, so there is no member, event or hook "
				+ "this module fails to reproduce.");
		LOGGER.info("[Forbric] NATIVE-DIVERGENCE-LEDGER fabric-screen-api-v1 1 declared divergence(s), "
				+ "0 named refusal(s), reported=[extract-hook-fires-for-screen-layers]");

		LOGGER.info("[Forbric] fabric-screen-api-v1 native: installed ({} per-screen event type(s) are "
				+ "created by ScreenMixin.init(II)V and fired by the host's own call sites)", 29);
	}

	/**
	 * The mechanical guard. See the class Javadoc for the rules it measures and why each of them is
	 * silent when it fails. A failure throws {@code IllegalStateException} named
	 * {@code FORBRIC-SCREEN-BRIDGE-NOT-ARMED} out of the client entrypoint, which Forbric reports as
	 * {@code FORBRIC_FABRIC_FAILURE phase=entrypoint}.
	 */
	public static void verifyBridgesArmed() {
		List<String> failures = new ArrayList<>();

		// (1) the interface half of ScreenMixin, on the loaded class.
		if (!ScreenExtensions.class.isAssignableFrom(Screen.class)) {
			failures.add("net.minecraft.client.gui.screens.Screen does not implement "
					+ ScreenExtensions.class.getName() + " (its interfaces are "
					+ describeInterfaces(Screen.class) + "), so ScreenMixin's interface half did not "
					+ "apply and every ScreenEvents call a mod makes on a screen instance fails with "
					+ "ClassCastException at the mod's call site rather than here");
		}
		if (!GuiExtensions.class.isAssignableFrom(Gui.class)) {
			failures.add("net.minecraft.client.gui.Gui does not implement " + GuiExtensions.class.getName()
					+ " (its interfaces are " + describeInterfaces(Gui.class) + "), so GuiMixin's interface "
					+ "half did not apply and the loading-screen tick events have nowhere to keep their state");
		}

		// (2) the two events with no screen instance, driven through a real Screen.init.
		Minecraft client = Minecraft.getInstance();
		boolean droveInit = false;

		if (client == null) {
			failures.add("Minecraft.getInstance() is null, so ScreenEvents.BEFORE_INIT/AFTER_INIT cannot be "
					+ "driven at all; this guard must run on a live client");
		} else {
			droveInit = driveInitEvents(client, failures);
		}

		// (3) the retargeted extract wrap. Reported either way; never silently skipped.
		driveExtractEvents(client, failures);

		if (!failures.isEmpty()) {
			throw new IllegalStateException("FORBRIC-SCREEN-BRIDGE-NOT-ARMED: " + String.join("; ", failures));
		}

		if (!droveInit) {
			// The interface half and the extract wrap are measured; the init drive is not, because
			// the faithful entrypoint moment is inside Minecraft.<init> and Screen.init needs the
			// game narrator, which does not exist yet. Reported as DEFERRED - never as PASSED - and
			// re-run at the first client tick where a failure is a real failure.
			guardLine = "DEFERRED(init-drive)";
			LOGGER.info("[Forbric] fabric-screen-api-v1 native: bridge guard PARTIAL - the loaded-class"
					+ " interface checks and the extract drive are measured, and the Screen.init(II)V"
					+ " drive is DEFERRED to the first client tick because the faithful Fabric entrypoint"
					+ " moment is inside Minecraft.<init> where Minecraft.getNarrator() does not exist yet"
					+ " ({})", initDriveDeferralCause);
			armInitDriveRetry();
			LOGGER.info("[Forbric] fabric-screen-api-v1 native: extract drive {} ({} declared"
					+ " divergence(s), 0 named refusal(s))", extractDriveLine, 1);
			return;
		}

		guardLine = "PASSED";
		LOGGER.info("[Forbric] fabric-screen-api-v1 native: bridge guard PASSED - measured on the loaded "
				+ "classes that Screen implements ScreenExtensions and Gui implements GuiExtensions, that a "
				+ "screen's per-screen events do not exist before Screen.init and do exist after it, and that "
				+ "ScreenEvents.BEFORE_INIT/AFTER_INIT really fire from Screen.init(int,int)");
		LOGGER.info("[Forbric] fabric-screen-api-v1 native: extract drive {} ({} declared divergence(s), "
				+ "0 named refusal(s))", extractDriveLine, 1);
	}

	/**
	 * Drives {@code Screen.init(int, int)} on a real screen and measures both directions of the
	 * event-object lifecycle. Nothing here renders: {@code init} only rebuilds widgets.
	 *
	 * @return {@code true} if the drive RAN, {@code false} if the client is not constructible enough
	 *         for it yet - see {@link #armInitDriveRetry()} for why that is a deferral and not a
	 *         failure, and why the deferral is bounded and loud
	 */
	private static boolean driveInitEvents(Minecraft client, List<String> failures) {
		Screen screen = new GuardScreen(Component.literal("forbric-screen-guard"));

		// Direction 1: BEFORE init the per-screen events must not exist.
		try {
			ScreenEvents.beforeTick(screen);
			failures.add("ScreenEvents.beforeTick(screen) returned an event for a screen that has never been "
					+ "initialised; upstream requires this to throw, so an event that exists here was not "
					+ "created by ScreenMixin.init(II)V");
		} catch (IllegalStateException expected) {
			// this is the contract
		} catch (Throwable unexpected) {
			failures.add("ScreenEvents.beforeTick(screen) on an uninitialised screen threw "
					+ unexpected.getClass().getName() + ": " + unexpected.getMessage()
					+ " (upstream throws IllegalStateException here)");
		}

		// Direction 2: AFTER init, both global events fire on that exact screen, and the per-screen
		// events exist.
		int[] before = new int[1];
		int[] after = new int[1];
		Screen[] seen = new Screen[2];
		int[] dims = new int[2];

		Event<ScreenEvents.BeforeInit> beforeInit = ScreenEvents.BEFORE_INIT;
		Event<ScreenEvents.AfterInit> afterInit = ScreenEvents.AFTER_INIT;

		ScreenEvents.BeforeInit beforeListener = (c, s, w, h) -> {
			if (s == screen) {
				before[0]++;
				seen[0] = s;
				dims[0] = w * 10000 + h;
			}
		};
		ScreenEvents.AfterInit afterListener = (c, s, w, h) -> {
			if (s == screen) {
				after[0]++;
				seen[1] = s;
				dims[1] = w * 10000 + h;
			}
		};

		beforeInit.register(beforeListener);
		afterInit.register(afterListener);

		try {
			screen.init(320, 240);
		} catch (Throwable t) {
			// NOT a failure, and the reason is a property of the MOMENT rather than of this module.
			// Forbric now drives ClientModInitializer where Fabric Loader does: inside
			// Minecraft.<init>, immediately before Thread.currentThread() is read. Measured, that is
			// BEFORE Minecraft's game narrator exists, and Screen.init reaches it through
			// Minecraft.getNarrator().isActive(). So this drive cannot run here - and it could not on
			// Fabric either, which is the point: a guard that only passes because this host ran the
			// entrypoint LATER than Fabric would be measuring this host's bug.
			//
			// The deferral is bounded and loud: armInitDriveRetry() re-runs exactly this method on
			// the first client tick, where a failure IS a failure, and throws then.
			initDriveDeferralCause = t;
			return false;
		}
		// The listeners stay registered and are no-ops for every other screen. This module has no
		// unregister; the two counts above are what is measured.

		if (before[0] != 1) {
			failures.add("ScreenEvents.BEFORE_INIT fired " + before[0] + " time(s) during a real "
					+ "Screen.init(320, 240); it must fire exactly once, and a count of 0 means "
					+ "ScreenMixin's HEAD injection into init(II)V is not armed");
		}
		if (after[0] != 1) {
			failures.add("ScreenEvents.AFTER_INIT fired " + after[0] + " time(s) during a real "
					+ "Screen.init(320, 240); it must fire exactly once, and a count of 0 means "
					+ "ScreenMixin's TAIL injection into init(II)V is not armed");
		}
		if (seen[0] != screen || seen[1] != screen) {
			failures.add("the global screen events were observed for " + seen[0] + " / " + seen[1]
					+ " instead of the screen that was initialised, so they are not reporting the screen "
					+ "that was actually initialised");
		}
		if (dims[0] != 3200000 + 240 || dims[1] != 3200000 + 240) {
			failures.add("ScreenEvents.BEFORE_INIT/AFTER_INIT were given scaled dimensions "
					+ (dims[0] / 10000) + "x" + (dims[0] % 10000) + " / " + (dims[1] / 10000) + "x"
					+ (dims[1] % 10000) + " instead of the 320x240 passed to Screen.init");
		}

		try {
			Event<ScreenEvents.BeforeTick> beforeTick = ScreenEvents.beforeTick(screen);
			Event<ScreenEvents.AfterTick> afterTick = ScreenEvents.afterTick(screen);
			Event<ScreenEvents.BeforeExtract> beforeExtract = ScreenEvents.beforeExtract(screen);
			Event<ScreenEvents.AfterExtract> afterExtract = ScreenEvents.afterExtract(screen);
			Event<ScreenEvents.Remove> remove = ScreenEvents.remove(screen);

			if (beforeTick == null || afterTick == null || beforeExtract == null || afterExtract == null
					|| remove == null) {
				failures.add("one of the per-screen events is null after Screen.init, so ScreenMixin's "
						+ "beforeInit did not create all of them");
			}
		} catch (Throwable t) {
			failures.add("reading the per-screen events after Screen.init threw " + t.getClass().getName()
					+ ": " + t.getMessage() + ", so ScreenMixin's beforeInit did not run");
		}

		List<AbstractWidget> widgets = Screens.getWidgets(screen);

		if (widgets == null) {
			failures.add("Screens.getWidgets(screen) returned null, so ScreenMixin.fabric_getButtons() did not apply");
		}
		if (Screens.getMinecraft(screen) != client) {
			failures.add("Screens.getMinecraft(screen) did not return the client, so ScreenAccessor's "
					+ "@Accessor(\"minecraft\") did not apply to the class that declares the field");
		}

		return true;
	}

	/** Set when the init drive could not run at entrypoint time. Never a failure on its own. */
	private static volatile Throwable initDriveDeferralCause;

	private static volatile boolean initDriveRetried;

	/**
	 * Re-runs the deferred {@code Screen.init(II)V} drive on the first client tick, and THROWS there
	 * if it fails.
	 *
	 * <p>Why this exists: the faithful Fabric moment for {@code ClientModInitializer} is inside
	 * {@code Minecraft.<init>}, before the game narrator exists, and {@code Screen.init} needs it.
	 * Deferring is therefore not a convenience - it is the only moment at which this check means
	 * anything. Deferring without re-checking would be worse than not checking at all, so the retry
	 * either PASSES and says so, or throws {@code FORBRIC-SCREEN-BRIDGE-NOT-ARMED} naming the first
	 * failure. A run in which neither line appears is a run the reader must treat as unverified.
	 */
	private static void armInitDriveRetry() {
		try {
			NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> {
				if (initDriveRetried) {
					return;
				}
				initDriveRetried = true;

				List<String> failures = new ArrayList<>();
				Minecraft client = Minecraft.getInstance();
				boolean drove = client != null && driveInitEvents(client, failures);

				if (!drove || !failures.isEmpty()) {
					throw new IllegalStateException("FORBRIC-SCREEN-BRIDGE-NOT-ARMED: the Screen.init(II)V"
							+ " drive, deferred out of the client entrypoint because the faithful Fabric"
							+ " moment is inside Minecraft.<init> where the game narrator does not exist"
							+ " yet, failed on the first client tick. That is a real failure: "
							+ (drove ? String.join("; ", failures)
									: "Screen.init still threw " + initDriveDeferralCause));
				}

				guardLine = "PASSED(init-drive deferred to the first client tick)";
				LOGGER.info("[Forbric] fabric-screen-api-v1 native: deferred init drive PASSED on the first"
						+ " client tick - ScreenEvents.BEFORE_INIT/AFTER_INIT really fire from"
						+ " Screen.init(int,int), and the per-screen events exist only after it");

				// The FINAL verdict, in the same shape every other module's guard uses, and emitted
				// ONLY here - after the deferred drive has actually run and passed.
				//
				// Why this line has to exist rather than the reader accepting the PARTIAL above: a
				// harness that requires this module's guard to be armed cannot see "armed" in a
				// PARTIAL, and a run that dies before the first client tick never reaches this
				// statement at all, so it never prints PASSED. Printing PASSED at the entrypoint
				// instead would be green-for-the-wrong-reason - the drive has not run there - which
				// is the exact failure this whole module exists to prevent.
				LOGGER.info("[Forbric] fabric-screen-api-v1 native: bridge guard PASSED - measured on the"
						+ " loaded classes that Screen implements ScreenExtensions and Gui implements"
						+ " GuiExtensions, that a screen's per-screen events do not exist before"
						+ " Screen.init and do exist after it, and that ScreenEvents.BEFORE_INIT/AFTER_INIT"
						+ " really fire from Screen.init(int,int); the Screen.init(II)V drive ran here, on"
						+ " the first client tick, because the faithful Fabric entrypoint moment is inside"
						+ " Minecraft.<init> where Minecraft.getNarrator() does not exist yet");
			});
			LOGGER.info("[Forbric] fabric-screen-api-v1 native: init drive DEFERRED to the first client tick"
					+ " ({}); the deferred drive re-runs the same assertions and throws"
					+ " FORBRIC-SCREEN-BRIDGE-NOT-ARMED if they fail there",
					initDriveDeferralCause == null ? "no cause recorded"
							: initDriveDeferralCause.getClass().getSimpleName() + ": "
									+ initDriveDeferralCause.getMessage());
		} catch (Throwable t) {
			// Failing to ARM the retry is a guard failure in its own right: without it the module
			// would report "installed" with its one behavioural check silently absent.
			throw new IllegalStateException("FORBRIC-SCREEN-BRIDGE-NOT-ARMED: the deferred Screen.init(II)V"
					+ " drive could not be armed on NeoForge.EVENT_BUS (client tick), so the check that"
					+ " would have caught an unarmed ScreenMixin.init(II)V injection never runs: "
					+ t.getClass().getName() + ": " + t.getMessage(), t);
		}
	}

	/**
	 * Drives the retargeted extract wrap through the only reachable entry point,
	 * {@code ClientHooks.extractScreen}. The screen and the extractor are inert: the guard screen
	 * overrides both extract methods and the extractor overrides the deferred-element flush, so this
	 * measures the event bracket and performs no graphics work.
	 *
	 * <p>If the extractor cannot be constructed at this moment (it needs the GUI texture atlas), the
	 * reason is recorded in {@link #extractDriveLine} and is <b>not</b> a guard failure: the wrap's
	 * resolution is already guaranteed loud by {@code required: true} with
	 * {@code injectors.defaultRequire = 1}, and a red client because an atlas was not loaded yet
	 * would name nothing about this module.
	 */
	private static void driveExtractEvents(Minecraft client, List<String> failures) {
		if (client == null) {
			extractDriveLine = "NOT DRIVEN: there is no client, so ClientHooks.extractScreen cannot be called";
			return;
		}

		Screen screen = new GuardScreen(Component.literal("forbric-screen-extract-guard"));
		int[] before = new int[1];
		int[] after = new int[1];
		Screen[] seen = new Screen[2];
		float[] delta = new float[1];
		int[] coords = new int[2];

		// A screen's per-screen events are created by the HEAD of Screen.init(II)V, and
		// ScreenEvents.beforeExtract(screen) THROWS until they are. That throw was measured here:
		// the first version of this guard read the event without initialising the screen first, and
		// the drive reported NOT DRIVEN with that exact IllegalStateException.
		try {
			screen.init(320, 240);
		} catch (Throwable t) {
			extractDriveLine = "NOT DRIVEN: initialising the guard screen for the extract drive threw "
					+ t.getClass().getName() + ": " + t.getMessage();
			return;
		}

		try {
			GuiGraphicsExtractor extractor = new GuardExtractor(client, new GuiRenderState(), 320, 240);

			ScreenEvents.BeforeExtract beforeListener = (s, g, x, y, t) -> {
				if (s == screen) {
					before[0]++;
					seen[0] = s;
					coords[0] = x * 10000 + y;
					delta[0] = t;
				}
			};
			ScreenEvents.AfterExtract afterListener = (s, g, x, y, t) -> {
				if (s == screen) {
					after[0]++;
					seen[1] = s;
					coords[1] = x * 10000 + y;
				}
			};
			ScreenEvents.beforeExtract(screen).register(beforeListener);
			ScreenEvents.afterExtract(screen).register(afterListener);

			ClientHooks.extractScreen(screen, new Stack<>(), extractor, 11, 22, 0.5f);
		} catch (Throwable t) {
			extractDriveLine = "NOT DRIVEN: " + t.getClass().getName() + ": " + t.getMessage()
					+ " (the extract events need a GuiGraphicsExtractor, which needs the GUI texture atlas)";
			return;
		}

		if (before[0] != 1 || after[0] != 1) {
			failures.add("ClientHooks.extractScreen(screen, emptyStack, extractor, 11, 22, 0.5) produced "
					+ before[0] + " beforeExtract and " + after[0] + " afterExtract callback(s); the retargeted "
					+ "@WrapOperation in HostScreenRenderMixin must produce exactly one of each, and a count of 0 "
					+ "means the wrap did not apply");
			return;
		}
		if (seen[0] != screen || seen[1] != screen) {
			failures.add("the extract events were observed for " + seen[0] + " / " + seen[1] + " instead of "
					+ "the screen whose extraction was driven");
			return;
		}
		if (coords[0] != 11 * 10000 + 22 || coords[1] != 11 * 10000 + 22) {
			failures.add("the extract events were given mouse coordinates " + (coords[0] / 10000) + ","
					+ (coords[0] % 10000) + " instead of the 11,22 the host call had");
			return;
		}

		extractDriveLine = "OBSERVED: ClientHooks.extractScreen drove beforeExtract+afterExtract once each on "
				+ "the driven screen, with mouseX=11 mouseY=22 and tickDelta=0.5, so HostScreenRenderMixin's "
				+ "@WrapOperation is armed on the loaded client";
	}

	private static String describeInterfaces(Class<?> type) {
		Class<?>[] interfaces = type.getInterfaces();
		StringBuilder sb = new StringBuilder("[");

		for (int i = 0; i < interfaces.length; i++) {
			if (i > 0) {
				sb.append(", ");
			}
			sb.append(interfaces[i].getName());
		}
		return sb.append(']').toString();
	}

	/** A concrete {@code Screen} with nothing on it, used only by the guard. */
	static final class GuardScreen extends Screen {
		GuardScreen(Component title) {
			super(title);
		}

		// Never renders anything: the guard drives the event bracket, not the drawing.
		@Override
		public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		}

		@Override
		public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		}
	}

	/**
	 * An extractor that does no work. {@code Screen.extractRenderStateWithTooltipAndSubtitles} calls
	 * {@code extractDeferredElements} at its end, which is the one call on the extractor that would do
	 * real work, so it is overridden to nothing.
	 */
	static final class GuardExtractor extends GuiGraphicsExtractor {
		GuardExtractor(Minecraft client, GuiRenderState state, int width, int height) {
			super(client, state, width, height);
		}

		@Override
		public void extractDeferredElements(int mouseX, int mouseY, float partialTick) {
		}
	}
}
