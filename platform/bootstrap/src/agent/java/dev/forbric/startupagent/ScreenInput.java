package dev.forbric.startupagent;

import dev.forbric.startupagent.ScreenProbe.ScreenInfo;
import dev.forbric.startupagent.ScreenProbe.WidgetInfo;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-game screen input and allowlisted screen dismissal.
 *
 * <p><b>Why this is an agent.</b> The pack runs on a hidden Windows desktop with no human and no
 * usable OS-level mouse injection (a private desktop has no visible cursor and synthetic Win32
 * input is unreliable there - measured on this host). A Java agent runs inside the game JVM, so it
 * can read the LIVE screen object and drive the SAME click path a player would, with no window
 * focus and no synthetic HID events. It is off unless a launcher explicitly sets
 * {@code -Dforbric.screenInput.autoDismiss=...} or {@code -Dforbric.screenInput.script=...}.
 *
 * <p><b>Honesty rules</b> (the whole point of the capability):
 * <ol>
 *   <li>Nothing is clicked before a real screen has been read. The driver takes the current
 *       {@code Gui.screen()}, its class, its title, the text of its components and every vanilla
 *       button reachable from it.</li>
 *   <li>Auto-dismiss is an ALLOWLIST. A screen is only acted on when a configured rule's required
 *       text is present AND the rule names the exact button label that is present. A screen that
 *       matches no rule is logged and left alone.</li>
 *   <li>Destructive labels are refused by the driver itself ({@link ScreenProbe#DESTRUCTIVE_WORDS}),
 *       so no config file can turn "Delete World" into a safe dismissal.</li>
 *   <li>Each decision and its evidence (screen class, title, button label, coordinates, rule id)
 *       is appended to {@code .forbric/screen-input.jsonl} and echoed to stdout, so a run's log
 *       explains exactly which click happened.</li>
 * </ol>
 *
 * <p>Everything here is reflection over the running game and the JDK; the agent has no compile
 * dependency on Minecraft. Any failure is logged and swallowed: a diagnostic that could abort the
 * launch would be worse than the screen it was meant to dismiss.
 */
public final class ScreenInput {
    // ---- Class names, never mod names. These are the host/game types the driver reads. ----
    private static final String MC_CLASS = "net.minecraft.client.Minecraft";
    private static final String KEY_EVENT_CLASS = "net.minecraft.client.input.KeyEvent";
    private static final String INPUT_CONSTANTS_CLASS = "com.mojang.blaze3d.platform.InputConstants";

    private final Instrumentation instrumentation;
    private final ScreenInputConfig autoDismiss;
    private final List<ScreenInputConfig.ScriptAction> script;
    private final Path gameDir;
    private final Path outFile;
    private final String agentArgs;

    private BufferedWriter log;

    // Game classes and members, discovered reflectively once the game class is loaded.
    private Class<?> mcClass;
    private Class<?> keyEventClass;
    private Class<?> inputConstantsClass;
    private Field guiField;
    private Method getInstanceMethod;
    private Method screenMethod;
    private Method executeMethod;
    private Constructor<?> keyEventConstructor;
    private Method getKeyMethod;
    private Method keyValueMethod;
    private Method glfwGetKeyScancode;

    // Statics used by the class-level API.
    private static volatile boolean enabled;

    // Tick state. Only the game thread's scheduled task touches these, so no locking.
    private String lastFingerprint;
    private long lastFingerprintAt;
    private boolean noRuleLoggedForCurrentScreen;
    private int dismissals;
    private final Set<String> dismissedFingerprints = new HashSet<>();
    private int scriptIndex;
    private long nextScriptActionAt;
    private boolean scriptFinished;
    private boolean scriptWaitingLogged;
    private boolean noScreenLogged;

    private ScreenInput(Instrumentation instrumentation, String agentArgs, ScreenInputConfig autoDismiss,
                        List<ScreenInputConfig.ScriptAction> script, Path gameDir, Path outFile) {
        this.instrumentation = instrumentation;
        this.agentArgs = agentArgs;
        this.autoDismiss = autoDismiss;
        this.script = script;
        this.gameDir = gameDir;
        this.outFile = outFile;
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * Called from {@code premain}. Returns immediately and installs nothing unless a screen-input
     * property is present, so an ordinary launch is unchanged.
     */
    public static void initialise(Instrumentation instrumentation, String agentArgs) {
        String autoDismissPath = System.getProperty("forbric.screenInput.autoDismiss", "").trim();
        String scriptPath = System.getProperty("forbric.screenInput.script", "").trim();
        if (autoDismissPath.isEmpty() && scriptPath.isEmpty()) {
            return;
        }
        enabled = true;
        try {
            Path gameDir = resolveGameDir(agentArgs);
            String out = System.getProperty("forbric.screenInput.out", "").trim();
            Path outFile = out.isEmpty()
                    ? gameDir.resolve(".forbric").resolve("screen-input.jsonl")
                    : Path.of(out).toAbsolutePath().normalize();

            ScreenInputConfig autoDismiss = autoDismissPath.isEmpty()
                    ? null
                    : ScreenInputConfig.loadAutoDismiss(Path.of(autoDismissPath).toAbsolutePath().normalize());
            List<ScreenInputConfig.ScriptAction> script = scriptPath.isEmpty()
                    ? null
                    : ScreenInputConfig.loadScript(Path.of(scriptPath).toAbsolutePath().normalize());

            ScreenInput driver = new ScreenInput(instrumentation, agentArgs, autoDismiss, script, gameDir, outFile);
            driver.openLog();
            driver.emitStart(autoDismissPath, scriptPath);
            Thread thread = new Thread(driver::runLoop, "forbric-screen-input");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            enabled = false;
            System.err.println("[forbric-screen-input] could not start: " + t);
            t.printStackTrace(System.err);
        }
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

    // ------------------------------------------------------------------ main loop

    private void runLoop() {
        try {
            while (true) {
                if (mcClass == null) {
                    if (!findMinecraft()) {
                        Thread.sleep(1000);
                        continue;
                    }
                    bindGameClasses();
                }
                Object minecraft = getInstanceMethod.invoke(null);
                if (minecraft == null) {
                    Thread.sleep(500);
                    continue;
                }
                scheduleTick(minecraft);
                int poll = autoDismiss == null ? 250 : autoDismiss.pollMillis;
                Thread.sleep(poll);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            event("error", "message", String.valueOf(t));
        }
    }

    private boolean findMinecraft() {
        for (Class<?> candidate : instrumentation.getAllLoadedClasses()) {
            if (MC_CLASS.equals(candidate.getName())) {
                mcClass = candidate;
                return true;
            }
        }
        return false;
    }

    private void bindGameClasses() throws Exception {
        ClassLoader loader = mcClass.getClassLoader();
        ScreenProbe.bind(loader);
        keyEventClass = Class.forName(KEY_EVENT_CLASS, false, loader);
        try {
            inputConstantsClass = Class.forName(INPUT_CONSTANTS_CLASS, false, loader);
            getKeyMethod = inputConstantsClass.getMethod("getKey", String.class);
            keyValueMethod = Class.forName(INPUT_CONSTANTS_CLASS + "$Key", false, loader).getMethod("getValue");
        } catch (Throwable noInputConstants) {
            inputConstantsClass = null;
        }
        try {
            Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW", false, loader);
            glfwGetKeyScancode = glfw.getMethod("glfwGetKeyScancode", int.class);
        } catch (Throwable noGlfw) {
            glfwGetKeyScancode = null;
        }

        guiField = mcClass.getField("gui");
        getInstanceMethod = mcClass.getMethod("getInstance");
        screenMethod = guiField.getType().getMethod("screen");
        executeMethod = mcClass.getMethod("execute", Runnable.class);
        keyEventConstructor = keyEventClass.getConstructor(int.class, int.class, int.class);
        emit("ready", "class", mcClass.getName(), "loader", String.valueOf(loader));
    }

    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    private void scheduleTick(Object minecraft) {
        if (!inFlight.compareAndSet(false, true)) {
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        Runnable task = () -> {
            try {
                tick(minecraft);
            } catch (Throwable t) {
                event("error", "stage", "tick", "message", String.valueOf(t));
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
            // The game thread is gone or the window is closing. The daemon will die with the JVM.
            sleepQuietly(1000);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ one observation

    private void tick(Object minecraft) throws Exception {
        Object gui = guiField.get(minecraft);
        Object screen = screenMethod.invoke(gui);
        if (screen == null) {
            if (!noScreenLogged && lastFingerprint != null) {
                emit("no-screen");
                noScreenLogged = true;
            }
            lastFingerprint = null;
            return;
        }
        noScreenLogged = false;

        ScreenInfo info = ScreenProbe.inspect(screen);
        long now = System.currentTimeMillis();
        if (!info.fingerprint.equals(lastFingerprint)) {
            lastFingerprint = info.fingerprint;
            lastFingerprintAt = now;
            noRuleLoggedForCurrentScreen = false;
            emitScreen(info);
        }
        long stableFor = now - lastFingerprintAt;

        maybeRunScript(screen, info, now);

        if (autoDismiss == null) {
            return;
        }
        if (dismissals >= autoDismiss.maxDismissals) {
            return;
        }
        if (stableFor < autoDismiss.settleMillis || dismissedFingerprints.contains(info.fingerprint)) {
            return;
        }
        if (ScreenProbe.hasDestructiveText(info)) {
            dismissedFingerprints.add(info.fingerprint);
            emit("denied", "screenClass", info.className, "title", info.title,
                    "reason", "screen-text-destructive");
            return;
        }
        ScreenInputConfig.Rule rule = matchRule(info);
        if (rule == null) {
            if (!noRuleLoggedForCurrentScreen) {
                noRuleLoggedForCurrentScreen = true;
                emit("no-rule", "screenClass", info.className, "title", info.title,
                        "buttons", String.join(" | ", ScreenProbe.labels(info)));
            }
            return;
        }
        WidgetInfo target = chooseButton(info, rule);
        if (target == null) {
            emit("rule-no-button", "rule", rule.id, "screenClass", info.className, "title", info.title);
            return;
        }
        if (ScreenProbe.isDestructiveLabel(target.label)) {
            emit("denied", "rule", rule.id, "button", target.label, "reason", "destructive-label");
            return;
        }
        boolean clicked = click(screen, target);
        dismissals++;
        dismissedFingerprints.add(info.fingerprint);
        event("dismiss", "rule", rule.id, "screenClass", info.className, "title", info.title,
                "button", target.label, "x", String.valueOf(target.x + target.width / 2),
                "y", String.valueOf(target.y + target.height / 2), "accepted", String.valueOf(clicked));
        emit("dismissed", "rule", rule.id, "button", target.label);
    }

    private ScreenInputConfig.Rule matchRule(ScreenInfo info) {
        for (ScreenInputConfig.Rule rule : autoDismiss.rules) {
            if (rule.matchesText(info.texts)) {
                return rule;
            }
        }
        return null;
    }

    private WidgetInfo chooseButton(ScreenInfo info, ScreenInputConfig.Rule rule) {
        for (String allowed : rule.buttons) {
            for (WidgetInfo widget : info.widgets) {
                if (widget.label.equalsIgnoreCase(allowed)) {
                    return widget;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ input

    /**
     * Clicks a matched widget through {@link ScreenProbe}, which is the single implementation of
     * "press this button the way a player would" shared with the debug auto-dismisser.
     */
    private boolean click(Object screen, WidgetInfo target) {
        return ScreenProbe.click(screen, target);
    }

    private boolean clickAt(Object screen, double x, double y) {
        boolean consumed = ScreenProbe.clickAt(screen, x, y);
        if (!consumed) {
            event("error", "stage", "script-click", "message", "screen did not consume the click");
        }
        return consumed;
    }

    private boolean pressKey(Object screen, String name) {
        if (inputConstantsClass == null) {
            event("error", "stage", "script-key", "message", "InputConstants is not available");
            return false;
        }
        String normalized = name.trim().toLowerCase(Locale.ROOT);
        String alias = switch (normalized) {
            case "return" -> "enter";
            case "esc" -> "escape";
            case "spacebar" -> "space";
            case "arrowup" -> "up";
            case "arrowdown" -> "down";
            case "arrowleft" -> "left";
            case "arrowright" -> "right";
            default -> normalized;
        };
        String constantName = alias.startsWith("key.keyboard.") ? alias : "key.keyboard." + alias;
        try {
            Object key = getKeyMethod.invoke(null, constantName);
            int keyCode = ((Number) keyValueMethod.invoke(key)).intValue();
            int scancode = 0;
            if (glfwGetKeyScancode != null) {
                try {
                    scancode = ((Number) glfwGetKeyScancode.invoke(null, keyCode)).intValue();
                } catch (Throwable ignored) {
                }
            }
            Object event = keyEventConstructor.newInstance(keyCode, scancode, 0);
            Object consumed = screen.getClass().getMethod("keyPressed", keyEventClass).invoke(screen, event);
            event("action", "action", "key", "screenClass", screen.getClass().getName(),
                    "key", constantName, "accepted", String.valueOf(Boolean.TRUE.equals(consumed)));
            return true;
        } catch (Throwable t) {
            event("error", "stage", "script-key", "key", name, "message", String.valueOf(t));
            return false;
        }
    }

    // ------------------------------------------------------------------ script

    private void maybeRunScript(Object screen, ScreenInfo info, long now) {
        if (script == null || scriptFinished) {
            return;
        }
        if (scriptIndex >= script.size()) {
            scriptFinished = true;
            emit("script-complete");
            return;
        }
        if (now < nextScriptActionAt) {
            return;
        }
        ScreenInputConfig.ScriptAction action = script.get(scriptIndex);
        if (action.isClick()) {
            if (screen == null) {
                if (!scriptWaitingLogged) {
                    scriptWaitingLogged = true;
                    emit("script-waiting", "reason", "no screen for click");
                }
                return;
            }
            boolean consumed = clickAt(screen, action.x, action.y);
            event("action", "action", "click", "screenClass", info.className, "title", info.title,
                    "x", String.valueOf(action.x.intValue()), "y", String.valueOf(action.y.intValue()),
                    "accepted", String.valueOf(consumed));
        } else if (action.isKey()) {
            if (screen == null) {
                if (!scriptWaitingLogged) {
                    scriptWaitingLogged = true;
                    emit("script-waiting", "reason", "no screen for key");
                }
                return;
            }
            pressKey(screen, action.key);
        } else {
            event("action", "action", "wait", "ms", String.valueOf(action.waitBeforeMs));
        }
        scriptWaitingLogged = false;
        scriptIndex++;
        nextScriptActionAt = now + 500;
        if (scriptIndex >= script.size()) {
            scriptFinished = true;
            emit("script-complete");
        }
    }

    // ------------------------------------------------------------------ logging

    private void emitStart(String autoDismissPath, String scriptPath) {
        emit("start",
                "pid", String.valueOf(ProcessHandle.current().pid()),
                "gameDir", String.valueOf(gameDir),
                "autoDismiss", autoDismissPath,
                "script", scriptPath,
                "rules", autoDismiss == null ? "0" : String.valueOf(autoDismiss.rules.size()),
                "pollMillis", autoDismiss == null ? "0" : String.valueOf(autoDismiss.pollMillis),
                "settleMillis", autoDismiss == null ? "0" : String.valueOf(autoDismiss.settleMillis),
                "maxDismissals", autoDismiss == null ? "0" : String.valueOf(autoDismiss.maxDismissals),
                "out", String.valueOf(outFile));
    }

    private void emitScreen(ScreenInfo info) {
        StringBuilder line = new StringBuilder();
        line.append("{\"event\":\"screen\",\"at\":\"").append(Instant.now()).append("\",\"class\":\"")
                .append(escape(info.className)).append("\",\"title\":\"").append(escape(info.title))
                .append("\",\"buttons\":[");
        for (int i = 0; i < info.widgets.size(); i++) {
            WidgetInfo widget = info.widgets.get(i);
            if (i > 0) {
                line.append(',');
            }
            line.append("{\"label\":\"").append(escape(widget.label)).append("\",\"x\":").append(widget.x)
                    .append(",\"y\":").append(widget.y).append(",\"w\":").append(widget.width)
                    .append(",\"h\":").append(widget.height).append('}');
        }
        line.append("],\"text\":[");
        boolean first = true;
        for (String text : info.texts) {
            if (text == null || text.isBlank()) {
                continue;
            }
            if (!first) {
                line.append(',');
            }
            first = false;
            line.append('"').append(escape(text)).append('"');
        }
        line.append("]}");
        writeLine(line.toString());
        emit("screen", "class", info.className, "title", info.title,
                "buttons", String.join(" | ", ScreenProbe.labels(info)));
    }

    private void emit(String eventName, String... keyValues) {
        StringBuilder line = new StringBuilder();
        line.append("{\"event\":\"").append(escape(eventName)).append("\",\"at\":\"").append(Instant.now()).append('"');
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            line.append(",\"").append(escape(keyValues[i])).append("\":\"").append(escape(keyValues[i + 1])).append('"');
        }
        line.append('}');
        writeLine(line.toString());
        StringBuilder human = new StringBuilder("[Forbric] SCREEN-INPUT ").append(eventName);
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            human.append(' ').append(keyValues[i]).append('=').append(keyValues[i + 1]);
        }
        System.out.println(human);
        System.out.flush();
    }

    private void event(String eventName, String... keyValues) {
        emit(eventName, keyValues);
    }

    private synchronized void writeLine(String line) {
        if (log == null) {
            return;
        }
        try {
            log.write(line);
            log.newLine();
            log.flush();
        } catch (IOException ignored) {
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
