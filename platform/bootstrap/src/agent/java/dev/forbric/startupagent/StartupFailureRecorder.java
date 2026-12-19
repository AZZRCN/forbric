package dev.forbric.startupagent;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Writes the durable record for a fatal startup.
 *
 * <p>The record is a plain JSON file at {@code <gameDir>/.forbric/startup-failure.json}, written
 * with {@link Files} and no logger, no FML object and no game state. That is deliberate: the
 * failure it exists for happened after mod loading had closed and left no {@code ERROR}/{@code
 * FATAL} line and no crash report, so a record that depends on the logging system being set up
 * would be absent exactly when it is needed. The same text is also appended to
 * {@code .forbric/startup-failure.log} and printed to stdout as
 * {@code FATAL FORBRIC_STARTUP_FAILURE ...} so log readers (the A/B matrix, triage) see it too.
 *
 * <p>Everything here is best-effort and never throws: this class is called from inside FML's
 * fatal-error reporting, where a secondary exception would replace the reason the user needs to
 * see with a stack trace about the recorder.
 */
public final class StartupFailureRecorder {
    /** Bumped if the JSON shape changes incompatibly; readers must check it. */
    public static final int SCHEMA = 1;

    public static final String RECORD_FILE = "startup-failure.json";
    public static final String LOG_FILE = "startup-failure.log";
    public static final String STAGE_FILE = "startup-stage.json";
    public static final String START_FILE = "startup-start.json";
    public static final String EXIT_FILE = "startup-exit.json";

    private static final Object LOCK = new Object();
    private static final int MAX_FRAMES = 14;
    private static final int MAX_CHAIN = 4;

    private static Path gameDir;
    private static Path stateDir;
    private static String initialisationNote = "";

    /** The primary throwable wins: it is the one closest to the real failure. */
    private static Throwable primary;
    private static String primarySource;
    private static String displayMessage;
    private static List<String> issues = List.of();
    private static List<String> issueMods = List.of();
    private static String issueCauseClass;
    private static Path modsPath;
    private static Path configPath;
    private static Path logPath;
    private static boolean written;

    private static final Pattern JSON_STAGE = Pattern.compile("\"stage\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern JSON_SUBJECT = Pattern.compile("\"subject\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern JSON_DETAIL = Pattern.compile("\"detail\"\\s*:\\s*\"([^\"]*)\"");

    private StartupFailureRecorder() {}

    // ------------------------------------------------------------------ lifecycle

    public static void initialise(String agentArgs) {
        Path dir = resolveGameDir(agentArgs);
        gameDir = dir;
        stateDir = dir.resolve(".forbric");
        try {
            Files.createDirectories(stateDir);
        } catch (Throwable t) {
            // A read-only game dir is still a failure worth writing somewhere; fall back below.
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

    static void noteInstrumentation(String note) {
        initialisationNote = note;
    }

    public static void writeStartMarker() {
        synchronized (LOCK) {
            String json = "{\"schema\":" + SCHEMA
                    + ",\"pid\":" + ProcessHandle.current().pid()
                    + ",\"startedAt\":" + quote(Instant.now().toString())
                    + ",\"gameDir\":" + quote(String.valueOf(gameDir))
                    + ",\"agentJar\":" + quote(currentAgentJar())
                    + ",\"instrumentation\":" + quote(initialisationNote)
                    + ",\"mainClass\":" + quote(System.getProperty("sun.java.command", ""))
                    + "}\n";
            writeAtomic(stateFile(START_FILE), json);
        }
    }

    public static void writeExitMarker() {
        synchronized (LOCK) {
            String json = "{\"schema\":" + SCHEMA
                    + ",\"pid\":" + ProcessHandle.current().pid()
                    + ",\"exitedAt\":" + quote(Instant.now().toString())
                    + ",\"cleanShutdown\":true"
                    + ",\"startupFailureRecorded\":" + written
                    + "}\n";
            writeAtomic(stateFile(EXIT_FILE), json);
        }
    }

    // ------------------------------------------------------------------ hooks

    /** Hook for {@code FatalErrorReporting.reportFatalError(Throwable)} and the console printer. */
    public static void recordThrowable(Throwable throwable) {
        record("fml-fatal-error-reporting", throwable, null, null, null, null);
    }

    /** Hook for a throwable that escaped a thread without FML's own reporting. */
    public static void recordUncaught(Throwable throwable) {
        record("uncaught-exception", throwable, null, null, null, null);
    }

    /** Hook for {@code FatalErrorReporting.reportFatalError(Throwable, Path, Path, Path)}. */
    public static void recordThrowableWithPaths(Throwable throwable, Path mods, Path config, Path log) {
        record("fml-fatal-error-reporting", throwable, mods, config, log, null);
    }

    /** Hook for {@code FatalErrorReporting.reportFatalError(String)} (headless / pre-log fatal). */
    public static void recordMessage(String message) {
        record("fml-fatal-error-display", null, null, null, null, message);
    }

    /** Hook for {@code ImmediateWindowHandler.displayFatalErrorAndExit(List, ...)}. */
    public static void recordIssues(List<?> reportedIssues) {
        List<String> rendered = new ArrayList<>();
        if (reportedIssues != null) {
            for (Object issue : reportedIssues) {
                if (rendered.size() >= 10) {
                    break;
                }
                rendered.add(truncate(String.valueOf(issue), 1200));
            }
        }
        synchronized (LOCK) {
            if (issues.isEmpty()) {
                issues = List.copyOf(rendered);
            }
            if (primary == null && displayMessage == null) {
                // A direct display call with neither a throwable nor a message: still record that
                // the fatal screen was reached, with the issue list as the reason.
                record("fatal-error-display-direct", null, null, null, null,
                        rendered.isEmpty() ? "FML displayFatalErrorAndExit was called" : String.join(" | ", rendered));
            } else if (written) {
                writeRecord();
            }
        }
    }

    private static void record(String source, Throwable throwable, Path mods, Path config,
                               Path log, String message) {
        synchronized (LOCK) {
            if (mods != null) {
                modsPath = mods;
            }
            if (config != null) {
                configPath = config;
            }
            if (log != null) {
                logPath = log;
            }
            if (throwable != null) {
                if (primary == null) {
                    primary = throwable;
                    primarySource = source;
                }
                extractIssues(throwable);
            }
            if (message != null && displayMessage == null) {
                displayMessage = message;
            }
            writeRecord();
            emitToStdout();
        }
    }

    /**
     * Reads FML's {@code ModLoadingIssue} list reflectively.
     *
     * <p>FML's top-level exception is usually just {@code ModLoadingException: Loading errors
     * encountered: ...} with no frame that names the mod; the mod ids and the real cause live in
     * its issue list. Reflection keeps the agent free of any FML compile-time dependency, so a
     * host that does not have these classes is simply not affected.
     */
    private static void extractIssues(Throwable throwable) {
        List<String> rendered = new ArrayList<>(issues);
        Set<String> mods = new LinkedHashSet<>(issueMods);
        collectIssues(throwable, rendered, mods, 0);
        issues = List.copyOf(rendered);
        issueMods = List.copyOf(mods);
    }

    private static void collectIssues(Throwable throwable, List<String> rendered,
                                      Set<String> mods, int depth) {
        if (throwable == null || depth > 4) {
            return;
        }
        try {
            var getIssues = throwable.getClass().getMethod("getIssues");
            Object value = getIssues.invoke(throwable);
            if (value instanceof Iterable<?> list) {
                for (Object issue : list) {
                    if (rendered.size() >= 10) {
                        break;
                    }
                    rendered.add(truncate(String.valueOf(issue), 1200));
                    try {
                        Object modInfo = issue.getClass().getMethod("affectedMod").invoke(issue);
                        if (modInfo != null) {
                            Object modId = modInfo.getClass().getMethod("getModId").invoke(modInfo);
                            if (modId != null) {
                                mods.add(String.valueOf(modId));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        Object cause = issue.getClass().getMethod("cause").invoke(issue);
                        if (cause instanceof Throwable causeThrowable && issueCauseClass == null) {
                            issueCauseClass = causeThrowable.getClass().getName();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable notAModLoadingException) {
            // Not FML's issue carrier; nothing to extract.
        }
        for (Throwable suppressed : throwable.getSuppressed()) {
            collectIssues(suppressed, rendered, mods, depth + 1);
        }
        collectIssues(throwable.getCause(), rendered, mods, depth + 1);
    }

    // ------------------------------------------------------------------ the record

    private static void writeRecord() {
        if (!written) {
            written = true;
        }
        Stage stage = selectStage();
        String json = buildJson(stage);
        Path file = stateFile(RECORD_FILE);
        writeAtomic(file, json);
        appendHumanLog(stage);
    }

    private static String buildJson(Stage stage) {
        StringBuilder b = new StringBuilder(4096);
        b.append("{\n");
        b.append("  \"schema\": ").append(SCHEMA).append(",\n");
        b.append("  \"recordedAt\": ").append(quote(Instant.now().toString())).append(",\n");
        b.append("  \"source\": ").append(quote(primarySource == null ? "fatal-error-display" : primarySource)).append(",\n");
        b.append("  \"pid\": ").append(ProcessHandle.current().pid()).append(",\n");
        b.append("  \"gameDir\": ").append(quote(String.valueOf(gameDir))).append(",\n");
        b.append("  \"stage\": ").append(quote(stage.name())).append(",\n");
        b.append("  \"stageEvidence\": ").append(array(stage.evidence())).append(",\n");
        b.append("  \"stageMarker\": ").append(stage.markerJson()).append(",\n");
        b.append("  \"currentMod\": ").append(orNull(stage.subjectMod())).append(",\n");
        b.append("  \"currentClass\": ").append(orNull(stage.subjectClass())).append(",\n");
        b.append("  \"affectedMods\": ").append(array(issueMods)).append(",\n");
        b.append("  \"displayMessage\": ").append(orNull(displayMessage == null ? null : truncate(displayMessage, 8000))).append(",\n");
        b.append("  \"reason\": ").append(quote(reason(stage))).append(",\n");
        b.append("  \"throwable\": ").append(throwableJson()).append(",\n");
        b.append("  \"issues\": ").append(array(issues)).append(",\n");
        b.append("  \"launch\": ").append(launchJson()).append("\n");
        b.append("}\n");
        return b.toString();
    }

    private static String reason(Stage stage) {
        String subject = stage.subjectMod() != null ? " (mod " + stage.subjectMod() + ")"
                : stage.subjectClass() != null ? " (class " + stage.subjectClass() + ")" : "";
        String what;
        if (primary != null) {
            what = primary.getClass().getName() + (primary.getMessage() == null ? "" : ": " + truncate(primary.getMessage(), 400));
        } else if (displayMessage != null) {
            what = truncate(displayMessage, 400);
        } else if (!issues.isEmpty()) {
            what = truncate(issues.get(0), 400);
        } else {
            what = "fatal startup error with no throwable";
        }
        return "fatal startup failure in stage " + stage.name() + subject + ": " + what;
    }

    private static String throwableJson() {
        if (primary == null) {
            return "null";
        }
        StringBuilder b = new StringBuilder(2048);
        b.append("{\n");
        b.append("    \"type\": ").append(quote(primary.getClass().getName())).append(",\n");
        b.append("    \"message\": ").append(orNull(primary.getMessage())).append(",\n");
        b.append("    \"frames\": ").append(array(frames(primary))).append(",\n");
        b.append("    \"chain\": ").append(chainJson()).append("\n");
        b.append("  }");
        return b.toString();
    }

    private static String chainJson() {
        StringBuilder b = new StringBuilder();
        b.append("[");
        Set<Throwable> seen = new LinkedHashSet<>();
        Throwable current = primary;
        int depth = 0;
        boolean first = true;
        while (current != null && depth < MAX_CHAIN && seen.add(current)) {
            if (!first) {
                b.append(",");
            }
            first = false;
            b.append("\n      {\"type\": ").append(quote(current.getClass().getName()))
                    .append(", \"message\": ").append(orNull(current.getMessage()))
                    .append(", \"frames\": ").append(array(frames(current))).append("}");
            current = current.getCause();
            depth++;
        }
        b.append("\n    ]");
        return b.toString();
    }

    private static List<String> frames(Throwable t) {
        List<String> out = new ArrayList<>();
        StackTraceElement[] trace = t.getStackTrace();
        for (int i = 0; i < trace.length && i < MAX_FRAMES; i++) {
            out.add(trace[i].toString());
        }
        if (trace.length > MAX_FRAMES) {
            out.add("... " + (trace.length - MAX_FRAMES) + " more frame(s) in the record's log file");
        }
        return out;
    }

    private static String launchJson() {
        StringBuilder b = new StringBuilder(2048);
        b.append("{\n");
        b.append("    \"mainClass\": ").append(orNull(System.getProperty("sun.java.command"))).append(",\n");
        b.append("    \"javaVersion\": ").append(quote(System.getProperty("java.version", ""))).append(",\n");
        b.append("    \"javaVendor\": ").append(quote(System.getProperty("java.vendor", ""))).append(",\n");
        b.append("    \"classpathEntries\": ").append(classpathEntryCount()).append(",\n");
        b.append("    \"classpathSha256\": ").append(quote(sha256Text(System.getProperty("java.class.path", "")))).append(",\n");
        String agentJar = currentAgentJar();
        Path agentJarPath = null;
        try {
            if (agentJar != null && !agentJar.isBlank()) {
                agentJarPath = Path.of(agentJar);
            }
        } catch (Throwable ignored) {
        }
        b.append("    \"commandLine\": ").append(orNull(commandLine())).append(",\n");
        b.append("    \"agentJar\": ").append(orNull(agentJar)).append(",\n");
        b.append("    \"agentJarSha256\": ").append(quote(sha256File(agentJarPath))).append(",\n");
        b.append("    \"jarSet\": ").append(jarSetJson()).append("\n");
        b.append("  }");
        return b.toString();
    }

    private static String jarSetJson() {
        // FML passes different path sets depending on which fatal path is taken (the 4-arg
        // reportFatalError receives mods/config/log, a direct display call may pass something
        // else), and a wrong-but-successful path here would silently produce an EMPTY jar set -
        // exactly the "which jar set?" question the record exists to answer. Try the known
        // locations in order and use the first one that actually contains jars.
        List<Path> candidates = new ArrayList<>();
        if (modsPath != null) {
            candidates.add(modsPath);
        }
        if (gameDir != null) {
            candidates.add(gameDir.resolve("mods"));
            candidates.add(gameDir);
        }
        Path chosenDir = null;
        List<Path> jars = new ArrayList<>();
        for (Path candidate : candidates) {
            List<Path> found = listJars(candidate);
            if (chosenDir == null && candidate != null && Files.isDirectory(candidate)) {
                chosenDir = candidate;
            }
            if (!found.isEmpty()) {
                chosenDir = candidate;
                jars = found;
                break;
            }
        }
        StringBuilder entries = new StringBuilder();
        entries.append("[");
        boolean first = true;
        MessageDigest rolling = digest();
        for (Path jar : jars) {
            String line = jar.getFileName() + "|" + size(jar) + "|" + sha256File(jar);
            if (rolling != null) {
                rolling.update(line.getBytes(StandardCharsets.UTF_8));
                rolling.update((byte) '\n');
            }
            if (!first) {
                entries.append(",");
            }
            first = false;
            entries.append(quote(line));
        }
        entries.append("]");
        return "{\n      \"dir\": " + orNull(chosenDir == null ? null : String.valueOf(chosenDir))
                + ",\n      \"count\": " + jars.size()
                + ",\n      \"sha256\": " + quote(rolling == null ? "" : hex(rolling.digest()))
                + ",\n      \"entries\": " + entries + "\n    }";
    }

    private static List<Path> listJars(Path dir) {
        List<Path> jars = new ArrayList<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return jars;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".jar"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(jars::add);
        } catch (Throwable ignored) {
        }
        return jars;
    }

    private static int classpathEntryCount() {
        String cp = System.getProperty("java.class.path", "");
        if (cp.isBlank()) {
            return 0;
        }
        return cp.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)).length;
    }

    private static String commandLine() {
        try {
            return ProcessHandle.current().info().commandLine().orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String currentAgentJar() {
        try {
            return Path.of(StartupFailureRecorder.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()).toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void appendHumanLog(Stage stage) {
        StringBuilder b = new StringBuilder(4096);
        b.append("=== ").append(Instant.now()).append(" stage=").append(stage.name()).append('\n');
        if (displayMessage != null) {
            b.append("displayMessage: ").append(displayMessage).append('\n');
        }
        if (!issues.isEmpty()) {
            b.append("issues:\n");
            for (String issue : issues) {
                b.append("  - ").append(issue).append('\n');
            }
        }
        if (primary != null) {
            StringWriter sw = new StringWriter();
            primary.printStackTrace(new PrintWriter(sw));
            b.append(sw);
        }
        try {
            Files.writeString(stateFile(LOG_FILE), b, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
        }
    }

    private static void emitToStdout() {
        try {
            String message = reason(selectStage());
            System.out.println("FATAL FORBRIC_STARTUP_FAILURE " + message.replace('\n', ' '));
            if (primary != null) {
                primary.printStackTrace(System.out);
            } else if (displayMessage != null) {
                System.out.println(displayMessage);
            }
            System.out.flush();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ stage

    /** The stage and the subject being processed, chosen from the marker and the throwable. */
    private record Stage(String name, String subjectMod, String subjectClass, List<String> evidence,
                         String markerStage, String markerSubject, String markerDetail) {
        String markerJson() {
            if (markerStage == null) {
                return "null";
            }
            return "{\"stage\": " + quote(markerStage)
                    + ", \"subject\": " + orNull(markerSubject)
                    + ", \"detail\": " + orNull(markerDetail) + "}";
        }
    }

    private static final List<String> KNOWN_STAGES = List.of(
            "mod-discovery", "conversion", "mixin", "entrypoint", "resource-reload", "render");

    private static Stage selectStage() {
        String markerStage = null;
        String markerSubject = null;
        String markerDetail = null;
        Path stageFile = stateFile(STAGE_FILE);
        try {
            if (Files.isRegularFile(stageFile)) {
                String raw = Files.readString(stageFile, StandardCharsets.UTF_8);
                markerStage = firstMatch(JSON_STAGE, raw);
                markerSubject = firstMatch(JSON_SUBJECT, raw);
                markerDetail = firstMatch(JSON_DETAIL, raw);
            }
        } catch (Throwable ignored) {
        }

        Set<String> evidence = new LinkedHashSet<>();
        String frameStage = classifyFromThrowable(evidence);
        String chosen;
        if (frameStage != null) {
            chosen = frameStage;
            evidence.add("throwable-frames");
        } else if (markerStage != null && KNOWN_STAGES.contains(markerStage)) {
            chosen = markerStage;
            evidence.add("stage-marker");
        } else {
            chosen = "unknown";
            evidence.add("no-signal");
        }
        String subjectMod = null;
        String subjectClass = null;
        if (!issueMods.isEmpty()) {
            // FML's own issue list names the mod that failed to load; that is more precise than
            // the last stage marker, which is only "what was running most recently".
            subjectMod = String.join(",", issueMods);
            subjectClass = issueCauseClass;
            evidence.add("mod-loading-issues");
        }
        String markerText = markerSubject == null ? "" : markerSubject;
        // Only trust the marker's subject when the marker is what chose the stage. If the
        // throwable's frames chose a different stage, the marker is "what ran before the fatal
        // operation" and naming it as the subject would be actively wrong (measured: a mixin
        // config failure was attributed to the last jar discovery had touched).
        boolean markerIsAuthoritative = subjectMod == null && markerStage != null && markerStage.equals(chosen);
        if (markerIsAuthoritative && markerText.contains(" -> ")) {
            // "modId -> entrypoint target", written by the platform before driving an entrypoint.
            int arrow = markerText.indexOf(" -> ");
            subjectMod = markerText.substring(0, arrow).trim();
            subjectClass = markerText.substring(arrow + 4).trim();
        } else if (markerIsAuthoritative && markerSubject != null && !markerSubject.isBlank()) {
            if (markerSubject.endsWith(".jar")) {
                subjectClass = markerSubject;
            } else {
                subjectMod = markerSubject;
            }
        }
        return new Stage(chosen, subjectMod, subjectClass, List.copyOf(evidence),
                markerStage, markerSubject, markerDetail);
    }

    /**
     * Structural stage classification. Deliberately names HOST infrastructure (FML, Mixin, vanilla
     * reload/render classes), never a mod: the stage must be derivable for a pack nobody has seen
     * before.
     */
    private static String classifyFromThrowable(Set<String> evidence) {
        if (primary != null) {
            for (Throwable t = primary; t != null; t = t.getCause()) {
                String message = t.getMessage();
                if (message != null && message.toLowerCase(java.util.Locale.ROOT).contains("entrypoint")) {
                    evidence.add("throwable-message:entrypoint");
                    return "entrypoint";
                }
            }
            String fromFrames = classifyFrames(primary, evidence);
            if (fromFrames != null) {
                return fromFrames;
            }
            for (Throwable t = primary.getCause(); t != null; t = t.getCause()) {
                fromFrames = classifyFrames(t, evidence);
                if (fromFrames != null) {
                    return fromFrames;
                }
            }
        }
        if (displayMessage != null) {
            String lower = displayMessage.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("entrypoint")) {
                evidence.add("display-message:entrypoint");
                return "entrypoint";
            }
            if (lower.contains("mixin")) {
                evidence.add("display-message:mixin");
                return "mixin";
            }
        }
        return null;
    }

    private static String classifyFrames(Throwable t, Set<String> evidence) {
        if (t == null) {
            return null;
        }
        for (StackTraceElement frame : t.getStackTrace()) {
            String cls = frame.getClassName();
            String combined = cls + "#" + frame.getMethodName();
            if (combined.startsWith("org.spongepowered.asm.mixin")
                    || cls.startsWith("net.fabricmc.mixin")
                    || combined.contains("MixinApply")) {
                evidence.add("frame:" + truncate(combined, 120));
                return "mixin";
            }
            if (cls.contains("SimpleReloadInstance") || cls.contains("ReloadableResourceManager")
                    || cls.contains("AsyncReloader") || cls.contains("MultiPackResourceManager")
                    || combined.contains("reload")) {
                evidence.add("frame:" + truncate(combined, 120));
                return "resource-reload";
            }
            if (cls.startsWith("com.mojang.blaze3d") || cls.contains("TextureAtlas")
                    || cls.contains("GlDevice") || cls.contains("GlStateManager")
                    || cls.contains("RenderSystem") || cls.startsWith("net.minecraft.client.renderer")
                    || combined.contains("AtlasManager")) {
                evidence.add("frame:" + truncate(combined, 120));
                return "render";
            }
            if (cls.contains("ModDiscoverer") || cls.contains("ModSorter")
                    || cls.contains("ModFileReader") || cls.contains("JarJarSelector")
                    || cls.contains("moddiscovery")) {
                evidence.add("frame:" + truncate(combined, 120));
                return "mod-discovery";
            }
            if (cls.contains("ClassProcessor") || cls.contains("transformation")
                    || cls.contains("MixinConnector")) {
                evidence.add("frame:" + truncate(combined, 120));
                return "conversion";
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ io helpers

    private static Path stateFile(String name) {
        return stateDir == null ? Path.of(name) : stateDir.resolve(name);
    }

    private static void writeAtomic(Path target, String text) {
        try {
            Files.createDirectories(target.getParent());
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(temp, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicUnsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            try {
                System.err.println("[forbric-startup-agent] could not write " + target + ": " + t);
            } catch (Throwable ignored) {
            }
        }
    }

    private static long size(Path path) {
        try {
            return Files.size(path);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String sha256Text(String text) {
        MessageDigest digest = digest();
        if (digest == null) {
            return "";
        }
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        return hex(digest.digest());
    }

    private static String sha256File(Path file) {
        if (file == null) {
            return "";
        }
        MessageDigest digest = digest();
        if (digest == null) {
            return "";
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return hex(digest.digest());
        } catch (Throwable t) {
            return "";
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder b = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            b.append(Character.forDigit((value >> 4) & 0xF, 16));
            b.append(Character.forDigit(value & 0xF, 16));
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ json helpers

    private static String quote(String value) {
        StringBuilder b = new StringBuilder(value.length() + 2);
        b.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
        return b.toString();
    }

    private static String orNull(String value) {
        return value == null ? "null" : quote(value);
    }

    private static String array(List<String> values) {
        StringBuilder b = new StringBuilder("[");
        boolean first = true;
        for (String value : values) {
            if (!first) {
                b.append(", ");
            }
            first = false;
            b.append(quote(value));
        }
        b.append("]");
        return b.toString();
    }

    private static String firstMatch(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? unescape(matcher.group(1)) : null;
    }

    private static String unescape(String value) {
        return value.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
