package dev.forbric.startupagent;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Debug-only hybrid auto-dismisser for non-official screens that block world entry.
 *
 * <p><b>What it is for.</b> The owner's requirement is
 * <i>"no NON-OFFICIAL screen may block world entry"</i>. "Non-official" is a package test:
 * a class outside {@code net.minecraft.*}. Vanilla screens are never touched, ever - a real
 * vanilla error (for example {@code DatapackLoadFailureScreen}) must stay visible.
 *
 * <p><b>It is a debug artifact, not a product feature.</b> It starts only when the launch passes
 * {@code -Dforbric.debug.autodismiss=true}; without that property {@link #initialise} returns
 * immediately, no transformer is registered and no thread starts, so an ordinary player is
 * unaffected. It also needs a world-open request ({@code --quickPlaySingleplayer} or one of the
 * multiplayer quick-play switches) to be present: the policy is only active while that flow is
 * in progress ({@code Minecraft.level == null}). Everything it does is logged to
 * {@code .forbric/debug-autodismiss.jsonl} and echoed as {@code [Forbric] DEBUG-AUTODISMISS ...}.
 *
 * <p><b>Two behaviours, decided per screen</b> (see {@link DebugAutoDismissPolicy}):
 * <ul>
 *   <li><b>SUPPRESS</b> a pure confirmation at the root: the screen is dropped at the
 *       {@code Gui.setScreen} hook before it is ever rendered, and the previous screen is kept.
 *       Logged {@code SUPPRESSED ... reason=pure-confirmation-no-input}.</li>
 *   <li><b>ANSWER</b> a confirmation whose positive button guards a world mutation, on the next
 *       tick, through the button's own click path. Logged
 *       {@code ANSWERED ... reason=side-effect-must-run}. Suppression is wrong here: the mod's
 *       own follow-up (apply fixes / migrate / backup) would not run, and the world could load
 *       with mismatched data.</li>
 * </ul>
 * <b>LEFT</b> screens (no positive button, text input, or selection list) stay visible; the
 * {@code net.minecraft.*} exclusion is logged as {@code VANILLA ... (no action)}. A per-class
 * loop guard stops acting after repeated identical screens.
 *
 * <p>All reads and clicks use {@link ScreenProbe}, the same live-screen reader the harness-only
 * {@link ScreenInput} uses, so there is one definition of "the button a player sees" and one
 * click path. A failure here must never abort the launch: every hook catches and logs.
 */
public final class DebugAutoDismiss {
    // ---- Class names, never mod names. ----
    private static final String MINECRAFT_CLASS = "net.minecraft.client.Minecraft";
    private static final String GUI_CLASS = "net.minecraft.client.gui.Gui";
    private static final String SCREEN_CLASS = "net.minecraft.client.gui.screens.Screen";

    /** Debug caps: a screen loop must never spin forever. */
    private static final int MAX_ANSWERS = 20;
    private static final int MAX_SUPPRESSIONS_PER_CLASS = 3;
    private static final int MAX_CONSECUTIVE_ANSWERS_PER_CLASS = 3;
    private static final long POLL_MILLIS = 100;

    private static final Object NULL = new Object();

    private static volatile boolean enabled;
    private static volatile DebugAutoDismiss instance;

    private static final ThreadLocal<Deque<Object>> PREVIOUS_SCREENS =
            ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<Boolean> RESTORING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final Instrumentation instrumentation;
    private final Path gameDir;
    private final Path outFile;
    private final boolean quickPlayRequested;

    private BufferedWriter log;

    // Game classes and members, discovered when Gui is first seen.
    private volatile boolean bound;
    private Class<?> mcClass;
    private Class<?> screenClass;
    private Field guiField;
    private Field levelField;
    private Field screenField;
    private Method getInstanceMethod;
    private Method guiScreenMethod;
    private Method guiSetScreenMethod;
    private Method screenRemovedMethod;
    private Method executeMethod;

    // Policy state. The setScreen hooks and the tick both run on the game thread, so these are
    // only touched there; answeredScreens is identity-based because a screen object is an
    // instance, not its text fingerprint.
    private final Set<Object> answeredScreens =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, Integer> suppressionsByClass = new ConcurrentHashMap<>();
    private final Map<String, Integer> answersByClass = new ConcurrentHashMap<>();
    private final Map<String, Integer> answerAttemptsByFingerprint = new ConcurrentHashMap<>();
    private final Set<String> loopBrokenClasses = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> loopBrokenFingerprints = Collections.synchronizedSet(new HashSet<>());
    private int answers;
    /** Debug-only after-join command state (see runAfterJoinCommand). */
    private boolean afterJoinDone;
    private long afterJoinFirstTryAt;
    private String lastAnsweredClass;
    private int consecutiveSameClass;

    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    private DebugAutoDismiss(Instrumentation instrumentation, Path gameDir, Path outFile,
                             boolean quickPlayRequested) {
        this.instrumentation = instrumentation;
        this.gameDir = gameDir;
        this.outFile = outFile;
        this.quickPlayRequested = quickPlayRequested;
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * Called from {@code premain}. Returns immediately and installs nothing unless
     * {@code -Dforbric.debug.autodismiss=true} is present, so an ordinary launch is unchanged.
     *
     * @return true when the debug mode was installed
     */
    public static boolean initialise(Instrumentation instrumentation, String agentArgs) {
        if (!requested()) {
            return false;
        }
        enabled = true;
        try {
            Path gameDir = resolveGameDir(agentArgs);
            String out = System.getProperty("forbric.debug.autodismiss.out", "").trim();
            Path outFile = out.isEmpty()
                    ? gameDir.resolve(".forbric").resolve("debug-autodismiss.jsonl")
                    : Path.of(out).toAbsolutePath().normalize();
            boolean quickPlay = quickPlayRequested();
            DebugAutoDismiss driver = new DebugAutoDismiss(instrumentation, gameDir, outFile, quickPlay);
            driver.openLog();
            driver.emitStart();
            instance = driver;

            // Register the setScreen hook before any game class is loaded. ASM is on the NeoForge
            // launch class path; if it is absent, degrade loudly to the tick-only half rather than
            // failing the launch.
            try {
                Class.forName("org.objectweb.asm.ClassReader");
                instrumentation.addTransformer(new DebugSetScreenTransformer(), false);
                driver.info("HOOK", "installed=Gui.setScreen root-suppression=true");
            } catch (Throwable noAsm) {
                driver.info("HOOK", "installed=false reason=asm-unavailable (" + noAsm + ")");
            }

            Thread thread = new Thread(driver::runLoop, "forbric-debug-autodismiss");
            thread.setDaemon(true);
            thread.start();
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(driver::stop,
                        "forbric-debug-autodismiss-exit"));
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            enabled = false;
            System.err.println("[forbric-debug-autodismiss] could not start: " + t);
            t.printStackTrace(System.err);
            return false;
        }
    }

    private static boolean requested() {
        String value = System.getProperty("forbric.debug.autodismiss", "").trim();
        return value.equalsIgnoreCase("true") || value.equals("1") || value.equalsIgnoreCase("yes");
    }

    private static boolean quickPlayRequested() {
        String command = System.getProperty("sun.java.command", "");
        if (containsQuickPlay(command)) {
            return true;
        }
        try {
            String[] arguments = ProcessHandle.current().info().arguments().orElse(new String[0]);
            for (String argument : arguments) {
                if (containsQuickPlay(argument)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean containsQuickPlay(String value) {
        return value != null && (value.contains("--quickPlaySingleplayer")
                || value.contains("--quickPlayMultiplayer")
                || value.contains("--quickPlayRealms"));
    }

    private static Path resolveGameDir(String agentArgs) {
        if (agentArgs != null && !agentArgs.isBlank()) {
            try {
                return Path.of(agentArgs.trim()).toAbsolutePath().normalize();
            } catch (Throwable ignored) {
            }
        }
        String property = System.getProperty("forbric.startup.gameDir");
        if (property != null && !property.isBlank()) {
            try {
                return Path.of(property).toAbsolutePath().normalize();
            } catch (Throwable ignored) {
            }
        }
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    private void openLog() throws IOException {
        Files.createDirectories(outFile.getParent());
        log = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private void stop() {
        info("STOP", "answers=" + answers + " suppressions=" + suppressionsByClass.values().stream()
                .mapToInt(Integer::intValue).sum());
        synchronized (this) {
            try {
                if (log != null) {
                    log.flush();
                    log.close();
                }
            } catch (IOException ignored) {
            }
        }
    }

    private void emitStart() {
        String priority = String.join(", ", DebugAutoDismissPolicy.POSITIVE_PRIORITY);
        info("START", "pid=" + ProcessHandle.current().pid()
                + " gameDir=" + gameDir
                + " out=" + outFile
                + " quickPlayRequested=" + quickPlayRequested
                + " worldOpenPredicate=quickplay-and-no-level"
                + " maxAnswers=" + MAX_ANSWERS
                + " maxSuppressionsPerClass=" + MAX_SUPPRESSIONS_PER_CLASS
                + " positivePriority=\"" + priority + "\"");
    }

    /** A diagnostic line that is not a decision (hook install, bind, stop). */
    private void info(String event, String human) {
        write(event, human, "message", human);
    }

    // ------------------------------------------------------------------ setScreen hook

    /**
     * Called at the entry of {@code Gui.setScreen}. Remembers the screen being replaced so a
     * suppressed screen can restore it. Never throws.
     */
    public static void beforeSetScreen(Object gui) {
        if (!enabled || Boolean.TRUE.equals(RESTORING.get())) {
            return;
        }
        try {
            Deque<Object> stack = PREVIOUS_SCREENS.get();
            Object previous = screenOf(gui);
            stack.push(previous == null ? NULL : previous);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Called immediately before every {@code return} of {@code Gui.setScreen}, after the new
     * screen has been initialised. Inspects it and, for a pure confirmation, drops it at the root
     * (the previous screen is kept). Never throws.
     */
    public static void afterSetScreen(Object gui) {
        DebugAutoDismiss driver = instance;
        if (!enabled || driver == null || Boolean.TRUE.equals(RESTORING.get())) {
            return;
        }
        try {
            driver.onScreenSet(gui);
        } catch (Throwable t) {
            driver.error("setScreen", t);
        }
    }

    private void onScreenSet(Object gui) {
        Object previous = popPrevious();
        if (!bind(gui.getClass())) {
            return;
        }
        Object current = screenOf(gui);
        if (current == null || current == previous) {
            return;
        }
        ScreenProbe.ScreenInfo info = ScreenProbe.inspect(current);
        logScreen(info);
        if (DebugAutoDismissPolicy.isVanilla(info.className)) {
            // Requirement: vanilla screens are never touched. This line is the proof.
            decision("VANILLA", "VANILLA class=" + info.className + " (no action)",
                    "action", "VANILLA", "screenClass", info.className, "title", info.title,
                    "reason", "vanilla-screen");
            return;
        }
        if (!worldOpenInProgress()) {
            decision("SKIPPED", "SKIPPED class=" + info.className
                            + " reason=not-in-world-open-flow",
                    "action", "SKIPPED", "screenClass", info.className, "title", info.title,
                    "reason", "not-in-world-open-flow");
            return;
        }
        DebugAutoDismissPolicy.Facts facts = factsOf(info);
        DebugAutoDismissPolicy.Decision decided = DebugAutoDismissPolicy.decide(facts);
        switch (decided.outcome) {
            case VANILLA -> decision("VANILLA", "VANILLA class=" + info.className + " (no action)",
                    "action", "VANILLA", "screenClass", info.className, "title", info.title,
                    "reason", "vanilla-screen");
            case LEFT_NO_POSITIVE -> decision("LEFT", "LEFT class=" + info.className
                            + " reason=no-positive-button (no action)",
                    "action", "LEFT", "screenClass", info.className, "title", info.title,
                    "reason", "no-positive-button");
            case LEFT_NEEDS_INPUT -> decision("LEFT", "LEFT class=" + info.className
                            + " reason=needs-human-input (" + decided.reason + ") (no action)",
                    "action", "LEFT", "screenClass", info.className, "title", info.title,
                    "reason", "needs-human-input", "detail", decided.reason);
            case SUPPRESS -> suppress(gui, current, previous, info, decided);
            case ANSWER -> {
                // The tick loop presses the button on the next tick; the decision is recorded
                // here so the reason is visible even if the click is refused.
                decision("DECISION", "DECISION class=" + info.className + " action=ANSWER button=\""
                                + decided.buttonLabel + "\" reason=" + decided.reason
                                + " evidence=\"" + decided.evidence + "\" (press next tick)",
                        "action", "ANSWER", "screenClass", info.className, "title", info.title,
                        "button", decided.buttonLabel, "reason", decided.reason,
                        "evidence", decided.evidence);
            }
        }
    }

    private void suppress(Object gui, Object current, Object previous,
                          ScreenProbe.ScreenInfo info, DebugAutoDismissPolicy.Decision decided) {
        String className = info.className;
        if (loopBrokenClasses.contains(className)) {
            decision("LEFT", "LEFT class=" + className + " reason=loop-break (no action)",
                    "action", "LEFT", "screenClass", className, "title", info.title,
                    "reason", "loop-break");
            return;
        }
        int count = suppressionsByClass.merge(className, 1, Integer::sum);
        if (count > MAX_SUPPRESSIONS_PER_CLASS) {
            loopBrokenClasses.add(className);
            decision("LOOP-BREAK", "LOOP-BREAK class=" + className + " suppressions=" + count
                            + " (no action)",
                    "action", "LOOP-BREAK", "screenClass", className, "title", info.title,
                    "reason", "same-class-suppressed-too-often", "count", String.valueOf(count));
            return;
        }

        RESTORING.set(Boolean.TRUE);
        boolean restoredOk = false;
        try {
            if (previous != null) {
                // Official path back: closes the suppressed screen (removed()/closing event) and
                // re-adds the one that was already up. The nested hook is skipped by RESTORING.
                guiSetScreenMethod.invoke(gui, previous);
            } else {
                // No previous screen: do not call setScreen(null), which would construct a title
                // screen when no level is loaded. Drop straight to "no screen" and clean up.
                screenField.set(gui, null);
                try {
                    screenRemovedMethod.invoke(current);
                } catch (Throwable ignored) {
                }
            }
            restoredOk = screenOf(gui) == previous;
        } catch (Throwable t) {
            error("suppress", t);
        } finally {
            RESTORING.set(Boolean.FALSE);
        }

        if (restoredOk) {
            decision("SUPPRESSED", "SUPPRESSED class=" + className + " title=\"" + info.title
                            + "\" reason=" + decided.reason,
                    "action", "SUPPRESSED", "screenClass", className, "title", info.title,
                    "button", decided.buttonLabel, "reason", decided.reason);
        } else {
            decision("DISMISS-ABANDONED", "DISMISS-ABANDONED class=" + className
                            + " reason=suppress-restore-failed (no action)",
                    "action", "DISMISS-ABANDONED", "screenClass", className, "title", info.title,
                    "reason", "suppress-restore-failed");
        }
    }

    private Object popPrevious() {
        Deque<Object> stack = PREVIOUS_SCREENS.get();
        Object value = stack.poll();
        return value == NULL ? null : value;
    }

    private boolean worldOpenInProgress() {
        if (!quickPlayRequested) {
            return false;
        }
        try {
            Object minecraft = getInstanceMethod.invoke(null);
            if (minecraft == null) {
                return false;
            }
            return levelField.get(minecraft) == null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object screenOf(Object gui) {
        try {
            return gui.getClass().getMethod("screen").invoke(gui);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------ tick loop (ANSWER)

    private void runLoop() {
        while (true) {
            try {
                if (!bound) {
                    if (!findMinecraft()) {
                        Thread.sleep(1000);
                        continue;
                    }
                    // Bind against Gui, not Minecraft: the screen field being read/written lives on
                    // Gui, and a Minecraft.class lookup for it fails with NoSuchFieldException.
                    Class<?> guiType;
                    try {
                        guiType = mcClass.getField("gui").getType();
                    } catch (Throwable t) {
                        error("bind-gui", t);
                        Thread.sleep(1000);
                        continue;
                    }
                    if (!bind(guiType)) {
                        Thread.sleep(1000);
                        continue;
                    }
                }
                Object minecraft = getInstanceMethod.invoke(null);
                if (minecraft == null) {
                    Thread.sleep(500);
                    continue;
                }
                scheduleTick(minecraft);
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                error("loop", t);
                sleepQuietly(1000);
            }
        }
    }

    /**
     * Debug-only after-join command, e.g. {@code -Dforbric.debug.afterJoinCommand=/tp @s 8000 120 8000}.
     *
     * <p>Why it exists: the harness has no way to type a chat command (ScreenInput only acts on
     * screens), but verifying whether the pack can generate NEW terrain (zfastnoise's
     * IllegalAccessError happens in createBiomes on any new chunk) needs the player moved to an
     * ungenerated area. Empty by default: no property, no behaviour. Runs once through the
     * integrated server's own command source (the same path ScreenInput/auto-dismiss uses for
     * debug), logs AFTERJOIN command=... result=..., and retries for up to 30 s while the command
     * returns 0 (the integrated server may not be ready yet).
     */
    private void runAfterJoinCommand(Object minecraft) {
        String command = System.getProperty("forbric.debug.afterJoinCommand", "").trim();
        if (command.isEmpty() || afterJoinDone) {
            return;
        }
        long now = System.currentTimeMillis();
        if (afterJoinFirstTryAt == 0L) {
            afterJoinFirstTryAt = now;
        }
        try {
            Object server = mcClass.getMethod("getSingleplayerServer").invoke(minecraft);
            if (server == null) {
                if (now - afterJoinFirstTryAt > 30000L) {
                    afterJoinDone = true;
                    info("AFTERJOIN", "skipped=no-integrated-server");
                }
                return;
            }
            Object commands = server.getClass().getMethod("getCommands").invoke(server);
            Object source = server.getClass().getMethod("createCommandSourceStack").invoke(server);
            Method perform = null;
            for (Method m : commands.getClass().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getName().equals("performPrefixedCommand") && p.length == 2 && p[1] == String.class) {
                    perform = m;
                    break;
                }
            }
            if (perform == null) {
                afterJoinDone = true;
                info("AFTERJOIN", "failed=no-performPrefixedCommand");
                return;
            }
            Object result = perform.invoke(commands, source, command);
            int code = result instanceof Integer i ? i : -1;
            if (code == 0 && now - afterJoinFirstTryAt <= 30000L) {
                return; // not ready yet; retry on the next tick
            }
            afterJoinDone = true;
            info("AFTERJOIN", "command=\"" + command + "\" result=" + code);
        } catch (Throwable t) {
            afterJoinDone = true;
            error("after-join-command", t);
        }
    }

    private boolean findMinecraft() {
        for (Class<?> candidate : instrumentation.getAllLoadedClasses()) {
            if (MINECRAFT_CLASS.equals(candidate.getName())) {
                mcClass = candidate;
                return true;
            }
        }
        return false;
    }

    private void scheduleTick(Object minecraft) {
        if (!inFlight.compareAndSet(false, true)) {
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        Runnable task = () -> {
            try {
                tick(minecraft);
            } catch (Throwable t) {
                error("tick", t);
            } finally {
                inFlight.set(false);
                done.countDown();
            }
        };
        try {
            executeMethod.invoke(minecraft, task);
            done.await(5, TimeUnit.SECONDS);
        } catch (Throwable cannotSchedule) {
            inFlight.set(false);
            sleepQuietly(1000);
        }
    }

    private void tick(Object minecraft) {
        if (!enabled) {
            return;
        }
        try {
            Object level = levelField.get(minecraft);
            if (level != null) {
                // Debug-only: once the client level exists the auto-dismiss has nothing left to do;
                // this is where an -Dforbric.debug.afterJoinCommand is run (see runAfterJoinCommand).
                runAfterJoinCommand(minecraft);
                return;
            }
            if (answers >= MAX_ANSWERS) {
                return;
            }
            if (!quickPlayRequested) {
                return;
            }
            Object gui = guiField.get(minecraft);
            Object screen = guiScreenMethod.invoke(gui);
            if (screen == null || answeredScreens.contains(screen)) {
                return;
            }
            ScreenProbe.ScreenInfo info = ScreenProbe.inspect(screen);
            if (DebugAutoDismissPolicy.isVanilla(info.className)) {
                return;
            }
            String className = info.className;
            if (loopBrokenClasses.contains(className)
                    || loopBrokenFingerprints.contains(info.fingerprint)) {
                return;
            }
            DebugAutoDismissPolicy.Decision decided =
                    DebugAutoDismissPolicy.decide(factsOf(info));
            if (decided.outcome != DebugAutoDismissPolicy.Outcome.ANSWER) {
                return;
            }

            int classAnswers = answersByClass.getOrDefault(className, 0);
            if (classAnswers >= MAX_CONSECUTIVE_ANSWERS_PER_CLASS) {
                loopBrokenClasses.add(className);
                decision("LOOP-BREAK", "LOOP-BREAK class=" + className + " answers=" + classAnswers
                                + " (no action)",
                        "action", "LOOP-BREAK", "screenClass", className, "title", info.title,
                        "reason", "same-class-answered-too-often",
                        "count", String.valueOf(classAnswers));
                answeredScreens.add(screen);
                return;
            }

            ScreenProbe.WidgetInfo target = findWidget(info.widgets, decided.buttonLabel);
            if (target == null) {
                answeredScreens.add(screen);
                abandoned(className, info.title, decided.buttonLabel, "button-not-found");
                return;
            }

            // Re-read immediately before clicking. A screen can be replaced, re-laid-out or lose
            // the button between the policy decision and this tick. Clicking the remembered widget
            // anyway would press something the driver cannot vouch for, so abandon the dismissal
            // (log DISMISS-ABANDONED, leave the screen up, never retry blindly).
            Object current = guiScreenMethod.invoke(gui);
            ScreenProbe.ScreenInfo fresh = ScreenProbe.inspect(screen);
            int priorAttempts = answerAttemptsByFingerprint.getOrDefault(info.fingerprint, 0);
            DebugAutoDismissPolicy.Escalation escalation =
                    DebugAutoDismissPolicy.escalationFor(priorAttempts);
            if (escalation == DebugAutoDismissPolicy.Escalation.LOOP_BREAK) {
                // Third appearance of the same fingerprint: stop. Leave the screen visible.
                loopBrokenFingerprints.add(info.fingerprint);
                answeredScreens.add(screen);
                decision("LOOP-BREAK", "LOOP-BREAK class=" + className + " fingerprint="
                                + shortFingerprint(info.fingerprint) + " appearances=" + (priorAttempts + 1)
                                + " (no action)",
                        "action", "LOOP-BREAK", "screenClass", className, "title", info.title,
                        "fingerprint", info.fingerprint, "reason", "same-fingerprint-appeared-again",
                        "count", String.valueOf(priorAttempts + 1));
                return;
            }

            String submitLabel = decided.buttonLabel;
            ScreenProbe.WidgetInfo actionTarget = null;
            boolean enableActionToggle = false;
            String escalationReason = null;
            if (escalation == DebugAutoDismissPolicy.Escalation.SAFE_POSITIVE
                    && ScreenProbe.isToggle(target.widget)) {
                // bclib's ConfirmFixScreen offers "Apply Fixes" as a CHECKBOX, not as a submit
                // button (javap: addCheckbox(bclib.datafixer.backupWarning.fix, ...)); the submit
                // is the generic positive ("Proceed") whose handler passes the checkbox states to
                // resolve(backup, applyFixes) (lambda$initContent$1). Clicking the label alone only
                // ticks the box, the screen stays up and the fix never runs - measured 2026-12-18
                // (21:12:14 ANSWERED button="Apply Fixes" accepted=true, then 40 minutes of nothing,
                // region .mca mtimes unchanged). So: enable the toggle when it is off, then submit
                // with the safe positive. Never flip a toggle off.
                actionTarget = findWidget(fresh.widgets, decided.buttonLabel);
                enableActionToggle = actionTarget != null && !ScreenProbe.isChecked(actionTarget.widget);
                submitLabel = DebugAutoDismissPolicy.choosePositive(ScreenProbe.labels(fresh));
                if (submitLabel == null) {
                    answeredScreens.add(screen);
                    abandoned(className, info.title, decided.buttonLabel, "no-submit-label-for-toggle");
                    return;
                }
                escalationReason = "first-answer-action-toggle";
                decision("TOGGLE-ENABLED", "TOGGLE-ENABLED class=" + className + " toggle=\""
                                + (actionTarget != null ? actionTarget.label : decided.buttonLabel)
                                + "\" submit=\"" + submitLabel + "\" enable=" + enableActionToggle
                                + " reason=" + escalationReason,
                        "action", "TOGGLE-ENABLED", "screenClass", className, "title", info.title,
                        "fingerprint", info.fingerprint,
                        "button", actionTarget != null ? actionTarget.label : decided.buttonLabel,
                        "reason", escalationReason, "submit", submitLabel,
                        "enable", String.valueOf(enableActionToggle));
            }
            if (escalation == DebugAutoDismissPolicy.Escalation.ESCALATE_ACTION) {
                // The safe positive did not stick: the same fingerprint is back. Try the screen's
                // action button (Apply Fixes / Fix / Repair / Migrate / Convert / Create Backup).
                // A toggle with such a label is not a command button: enable it only when it is
                // off, then submit through the safe positive. Never flip a toggle off.
                String actionLabel = DebugAutoDismissPolicy.chooseAction(ScreenProbe.labels(fresh));
                if (actionLabel != null) {
                    actionTarget = findWidget(fresh.widgets, actionLabel);
                }
                if (actionTarget != null) {
                    if (ScreenProbe.isToggle(actionTarget.widget)) {
                        enableActionToggle = !ScreenProbe.isChecked(actionTarget.widget);
                        submitLabel = decided.buttonLabel;
                        escalationReason = enableActionToggle
                                ? "same-fingerprint-action-toggle-enabled"
                                : "same-fingerprint-action-toggle-already-on";
                    } else {
                        submitLabel = actionLabel;
                        escalationReason = "same-fingerprint-action-button";
                    }
                } else {
                    escalationReason = "same-fingerprint-no-action-button";
                }
                decision("ESCALATED", "ESCALATED class=" + className + " fingerprint="
                                + shortFingerprint(info.fingerprint)
                                + " button=\"" + (actionTarget != null ? actionTarget.label : submitLabel)
                                + "\" reason=" + escalationReason + " submit=\"" + submitLabel + "\"",
                        "action", "ESCALATED", "screenClass", className, "title", info.title,
                        "fingerprint", info.fingerprint,
                        "button", actionTarget != null ? actionTarget.label : submitLabel,
                        "reason", escalationReason, "submit", submitLabel);
            }

            String abandon = DebugAutoDismissPolicy.abandonmentReason(
                    current == screen, info.fingerprint, fresh.fingerprint,
                    submitLabel, ScreenProbe.labels(fresh), true);
            if (abandon != null) {
                answerAttemptsByFingerprint.merge(info.fingerprint, 1, Integer::sum);
                answeredScreens.add(screen);
                abandoned(className, info.title, submitLabel, abandon);
                return;
            }
            ScreenProbe.WidgetInfo submitTarget = findWidget(fresh.widgets, submitLabel);
            if (submitTarget == null) {
                answerAttemptsByFingerprint.merge(info.fingerprint, 1, Integer::sum);
                answeredScreens.add(screen);
                abandoned(className, info.title, submitLabel, "button-vanished");
                return;
            }

            if (enableActionToggle && actionTarget != null) {
                boolean toggled = ScreenProbe.click(screen, actionTarget);
                decision("TOGGLE-CLICK", "TOGGLE-CLICK " + ScreenProbe.lastClick + " toggled=" + toggled,
                        "action", "TOGGLE-CLICK", "screenClass", className, "title", info.title,
                        "button", actionTarget.label, "detail", ScreenProbe.lastClick,
                        "toggled", String.valueOf(toggled));
                if (!toggled) {
                    answerAttemptsByFingerprint.merge(info.fingerprint, 1, Integer::sum);
                    answers++;
                    answeredScreens.add(screen);
                    abandoned(className, info.title, actionTarget.label, "action-toggle-click-refused");
                    return;
                }
            }

            int x = submitTarget.x + Math.max(1, submitTarget.width) / 2;
            int y = submitTarget.y + Math.max(1, submitTarget.height) / 2;
            boolean accepted = ScreenProbe.click(screen, submitTarget);
            String clickDetail = ScreenProbe.lastClick;
            String screenAfter = "";
            try {
                Object after = guiScreenMethod.invoke(gui);
                screenAfter = after == null ? "null" : after.getClass().getName();
            } catch (Throwable ignored) {
            }
            // Count the attempt against the session and fingerprint caps even when it is refused,
            // so a screen that rejects the click or comes back can never spin the tick loop.
            answerAttemptsByFingerprint.merge(info.fingerprint, 1, Integer::sum);
            answers++;
            answeredScreens.add(screen);
            if (!accepted) {
                abandoned(className, info.title, submitTarget.label, "click-refused");
                return;
            }

            answersByClass.merge(className, 1, Integer::sum);
            if (className.equals(lastAnsweredClass)) {
                consecutiveSameClass++;
            } else {
                lastAnsweredClass = className;
                consecutiveSameClass = 1;
            }

            boolean escalated = escalation == DebugAutoDismissPolicy.Escalation.ESCALATE_ACTION;
            decision("ANSWERED", "ANSWERED class=" + className + " title=\"" + info.title
                            + "\" button=\"" + submitTarget.label + "\" x=" + x + " y=" + y
                            + " accepted=true reason=" + decided.reason
                            + " evidence=\"" + decided.evidence + "\""
                            + " escalated=" + escalated
                            + (escalationReason != null ? " toggle=" + escalationReason : "")
                            + " click=[" + clickDetail + "] screenAfter=" + screenAfter,
                    "action", "ANSWERED", "screenClass", className, "title", info.title,
                    "button", submitTarget.label, "x", String.valueOf(x), "y", String.valueOf(y),
                    "accepted", "true", "reason", decided.reason,
                    "evidence", decided.evidence, "escalated", String.valueOf(escalated),
                    "click", clickDetail, "screenAfter", screenAfter);

            if (consecutiveSameClass > MAX_CONSECUTIVE_ANSWERS_PER_CLASS) {
                loopBrokenClasses.add(className);
                decision("LOOP-BREAK", "LOOP-BREAK class=" + className + " consecutive="
                                + consecutiveSameClass + " (no action)",
                        "action", "LOOP-BREAK", "screenClass", className, "title", info.title,
                        "reason", "same-class-in-a-row",
                        "count", String.valueOf(consecutiveSameClass));
            }
        } catch (Throwable t) {
            error("tick-observe", t);
        }
    }

    private static String shortFingerprint(String fingerprint) {
        if (fingerprint == null) {
            return "0";
        }
        return Integer.toHexString(fingerprint.hashCode());
    }

    private static ScreenProbe.WidgetInfo findWidget(List<ScreenProbe.WidgetInfo> widgets, String label) {
        if (label == null) {
            return null;
        }
        for (ScreenProbe.WidgetInfo widget : widgets) {
            if (widget.label != null && widget.label.trim().equalsIgnoreCase(label.trim())) {
                return widget;
            }
        }
        return null;
    }

    /**
     * A decided dismissal could not be performed against the live screen. Log it, leave the screen
     * exactly as it is, and never retry blindly. This is the failure-safe path required because a
     * debug tool must never press a button it can no longer see.
     */
    private void abandoned(String className, String title, String button, String reason) {
        decision("DISMISS-ABANDONED", "DISMISS-ABANDONED class=" + className + " title=\"" + title
                        + "\" button=\"" + button + "\" reason=" + reason + " (no action)",
                "action", "DISMISS-ABANDONED", "screenClass", className, "title", title,
                "button", button, "reason", reason);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ binding

    private synchronized boolean bind(Class<?> guiClass) {
        if (bound) {
            return true;
        }
        try {
            ClassLoader loader = guiClass.getClassLoader();
            ScreenProbe.bind(loader);
            screenClass = Class.forName(SCREEN_CLASS, false, loader);
            mcClass = Class.forName(MINECRAFT_CLASS, false, loader);
            guiField = mcClass.getField("gui");
            levelField = mcClass.getField("level");
            screenField = guiClass.getDeclaredField("screen");
            screenField.setAccessible(true);
            getInstanceMethod = mcClass.getMethod("getInstance");
            guiScreenMethod = guiClass.getMethod("screen");
            guiSetScreenMethod = guiClass.getMethod("setScreen", screenClass);
            screenRemovedMethod = screenClass.getMethod("removed");
            executeMethod = mcClass.getMethod("execute", Runnable.class);
            bound = true;
            info("BOUND", "class=" + MINECRAFT_CLASS + " loader=" + loader);
            return true;
        } catch (Throwable t) {
            error("bind", t);
            return false;
        }
    }

    private static DebugAutoDismissPolicy.Facts factsOf(ScreenProbe.ScreenInfo info) {
        return new DebugAutoDismissPolicy.Facts(info.className, info.title, info.texts,
                ScreenProbe.labels(info), info.hasTextInput, info.hasSelectionList);
    }

    // ------------------------------------------------------------------ logging

    private void logScreen(ScreenProbe.ScreenInfo info) {
        String buttons = String.join(" | ", ScreenProbe.labels(info));
        String human = "SCREEN class=" + info.className
                + " title=\"" + info.title + "\""
                + " buttons=\"" + buttons + "\""
                + " textInput=" + info.hasTextInput
                + " selectionList=" + info.hasSelectionList;
        write("SCREEN", human, "class", info.className, "title", info.title,
                "buttons", buttons, "textInput", String.valueOf(info.hasTextInput),
                "selectionList", String.valueOf(info.hasSelectionList));
    }

    private void decision(String event, String human, String... keyValues) {
        write(event, human, keyValues);
    }

    private synchronized void write(String event, String human, String... keyValues) {
        StringBuilder json = new StringBuilder();
        json.append("{\"event\":\"").append(escape(event))
                .append("\",\"at\":\"").append(Instant.now()).append('"');
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            json.append(",\"").append(escape(keyValues[i])).append("\":\"")
                    .append(escape(keyValues[i + 1])).append('"');
        }
        json.append('}');
        if (log != null) {
            try {
                log.write(json.toString());
                log.newLine();
                log.flush();
            } catch (IOException ignored) {
            }
        }
        System.out.println("[Forbric] DEBUG-AUTODISMISS " + human);
        System.out.flush();
    }

    private void error(String stage, Throwable t) {
        try {
            write("ERROR", "ERROR stage=" + stage + " message=\"" + t + "\"",
                    "stage", stage, "message", String.valueOf(t));
        } catch (Throwable ignored) {
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.toString();
    }
}
