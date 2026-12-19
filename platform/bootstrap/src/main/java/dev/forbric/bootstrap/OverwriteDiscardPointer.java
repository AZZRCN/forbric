package dev.forbric.bootstrap;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The launch-side pointer to the {@code @Overwrite}-versus-NeoForge report, and the staleness
 * check that keeps it honest.
 *
 * <h2>Why this exists</h2>
 * {@code platform/bootstrap/scripts/mixin-scope/run-overwrite-discard.cmd} reports, per target,
 * what a mod's {@code @Overwrite} silently discards from a method NeoForge's own patch changed
 * (four real cases on the project's corpus, one of them HIGH: lithium's
 * {@code ServerChunkCache.getChunk}, where NeoForge's deadlock guard on the in-flight-chunk path
 * is undone). It is a <b>build-time pass</b>: the A/B pair needs NeoForm's intermediate
 * artifacts, a whole-corpus scan and an LCS method diff. None of that belongs in a
 * {@code ClassProcessor} that runs on every class, and none of it is repeated here.
 *
 * <p>What was missing is that nothing in a launch ever mentioned the report, so a user had to
 * already know the driver existed. <b>A check nobody runs is a check that does not exist.</b>
 * This class is that pointer -- and nothing else.
 *
 * <h2>The rule that makes the pointer honest</h2>
 * A pointer naming a file that is stale, or absent, is <b>worse than no pointer</b>: it implies
 * "we checked" when we did not. So the pointer never says "clean". It says which of four things
 * is true, by name:
 *
 * <ul>
 *   <li>{@code CURRENT} -- the report exists and is not older than the artifacts it describes.
 *       The report is named; the artifacts and their timestamps are named, so the claim can be
 *       audited.</li>
 *   <li>{@code STALE} -- the report is older than an artifact it describes, or it describes a
 *       different NeoForm patch step than the one that produced the deployed jar. The offending
 *       artifact is named and the run does NOT get a clean bill of health.</li>
 *   <li>{@code ABSENT} -- there is no report at the configured path. Said plainly, with the
 *       command that produces it.</li>
 *   <li>{@code UNVERIFIED} -- the report exists but currency cannot be established (the
 *       deployed jar or the NeoForm manifest chain could not be located, or the report does not
 *       name the A/B inputs it used). Also never a clean bill of health.</li>
 * </ul>
 *
 * <h2>What is deliberately NOT here</h2>
 * No A/B source diff, no corpus scan, no LCS, no zip entry is ever read. The only work done is:
 * read one small Markdown header, stat three paths, and (to tie the report to the deployed
 * build) identify the deployed Minecraft jar in NeoForm's own manifest chain. That identification
 * hashes candidate {@code *_output.jar} files whose size equals the deployed jar's, which is the
 * same identity test {@code OverwriteDiscardScope} already relies on; it does not open the
 * source zips at all.
 *
 * <h2>Behaviour neutrality</h2>
 * Every path through this class emits at most one line through {@link Trace} and returns. It
 * throws nothing outward ({@link #announce} catches everything). It cannot change a launch
 * outcome, which is the same standard {@link MixinLayoutPreflight} is held to.
 */
final class OverwriteDiscardPointer {

    /** Configures the report path. Unset means {@code <gameDir>/.forbric/overwrite-discard.md}. */
    static final String PROP_REPORT = "forbric.overwriteDiscard.report";

    /** {@code off} disables just this pointer; the rest of the preflight is unaffected. */
    static final String PROP_MODE = "forbric.overwriteDiscard.pointer";

    /** Escape hatch for the NeoForm cache; the default is the one NeoForm itself writes. */
    static final String PROP_CACHE = "forbric.overwriteDiscard.neoformCache";

    /** The report file the launch side looks for inside the game directory. */
    static final String GAME_DIR_REPORT = "overwrite-discard.md";

    /** The driver that produces the report. Named in the ABSENT line so it is actionable. */
    static final String COMMAND = "platform\\bootstrap\\scripts\\mixin-scope\\run-overwrite-discard.cmd";

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private OverwriteDiscardPointer() {}

    /**
     * Emits exactly one report-currency line for this launch, or nothing when disabled.
     *
     * @param token the preflight's own token, so the line travels with the diagnosis it belongs to
     */
    static void announce(String token) {
        if (disabled()) {
            return;
        }
        try {
            emit(token);
        } catch (Throwable t) {
            // Same policy as the preflight: a diagnostic must never be the reason a launch dies.
            Trace.warn(token + " the @Overwrite-vs-NeoForge report pointer could not run, so the"
                    + " launch has NO discard report and this is not a clean result: " + t);
        }
    }

    private static void emit(String token) {
        Path gameDir = GameDirectory.resolve();
        Path report = reportPath(gameDir);

        if (report == null) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: ABSENT -- the game directory could"
                    + " not be resolved, so the report location is unknown. Nothing has checked"
                    + " whether an @Overwrite discards a NeoForge change, and this line is NOT a"
                    + " clean result. Report path: -D" + PROP_REPORT + "=<path>; produce one with "
                    + COMMAND + ".");
            return;
        }

        if (!Files.isRegularFile(report)) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: ABSENT -- there is no report at "
                    + report + ". Nothing has checked whether an @Overwrite discards a NeoForge"
                    + " change for this build, and this line is NOT a clean result. Produce it with"
                    + " `" + COMMAND + " <mods-dir> <label>"
                    + (gameDir == null ? "" : " \"" + gameDir + "\"")
                    + "`, or point at an existing one with -D" + PROP_REPORT + "=<path>.");
            return;
        }

        String[] refs = readReportInputs(report);
        if (refs == null) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: UNVERIFIED -- " + report
                    + " exists but does not name the A (`patch_*_output.zip`) and B"
                    + " (`applyNeoforgePatches_*_output.zip`) inputs it was computed from, so this"
                    + " launch cannot tell whether it describes the running build. Treat it as NOT a"
                    + " clean result until it is regenerated: " + COMMAND + ".");
            return;
        }

        GameClassSources.Source source = GameClassSources.resolve();
        if (source == null || source.path() == null || !Files.isRegularFile(source.path())) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: UNVERIFIED -- " + report
                    + " exists, but the deployed NeoForge-patched Minecraft jar could not be"
                    + " located, so the report's currency cannot be established. This is NOT a clean"
                    + " result. -D" + PROP_REPORT + "=<path> overrides the report path.");
            return;
        }
        Path runtime = source.path().toAbsolutePath().normalize();

        Chain chain = chainFor(runtime);
        if (chain == null) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: UNVERIFIED -- " + report
                    + " exists, but the NeoForm patch step behind the deployed jar (" + runtime
                    + ") could not be identified, so the report's currency cannot be established."
                    + " This is NOT a clean result. -D" + PROP_CACHE + "=<dir> overrides the NeoForm"
                    + " cache the chain is read from.");
            return;
        }

        String reportA = baseName(refs[0]);
        String reportB = baseName(refs[1]);
        String chainA = baseName(chain.pre.toString());
        String chainB = baseName(chain.post.toString());

        if (!chainA.equalsIgnoreCase(reportA) || !chainB.equalsIgnoreCase(reportB)) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: STALE -- " + report + " describes"
                    + " the NeoForm patch step A=" + reportA + " B=" + reportB + ", but the deployed"
                    + " jar (" + runtime + ") was produced by A=" + chainA + " B=" + chainB + ". The"
                    + " report therefore describes a DIFFERENT build and is NOT a clean bill of"
                    + " health for this launch. Re-run: " + COMMAND + ".");
            return;
        }

        long reportTime = millis(report);
        Artifact newest = newest(new Artifact("the NeoForge-patched Minecraft jar", runtime),
                new Artifact("A (`" + chainA + "`)", chain.pre),
                new Artifact("B (`" + chainB + "`)", chain.post));
        if (newest.time > reportTime) {
            Trace.warn(token + " @Overwrite-vs-NeoForge report: STALE -- " + report + " was written "
                    + stamp(reportTime) + " but " + newest.what + " at " + newest.path + " was written "
                    + stamp(newest.time) + ", i.e. AFTER the report. The report describes an earlier"
                    + " build and is NOT a clean bill of health for this launch. Re-run: "
                    + COMMAND + ".");
            return;
        }

        Trace.info(token + " @Overwrite-vs-NeoForge report: CURRENT -- " + report + " (written "
                + stamp(reportTime) + ") is not older than the artifacts it describes: patched jar "
                + runtime + " (" + stamp(millis(runtime)) + "), A " + chainA + " ("
                + stamp(millis(chain.pre)) + "), B " + chainB + " (" + stamp(millis(chain.post))
                + "). What a mod's @Overwrite discards is in that report; the scan itself is a"
                + " build-time pass and does not run in this launch.");
    }

    private static boolean disabled() {
        String mode = System.getProperty(PROP_MODE, "on").toLowerCase(Locale.ROOT);
        return mode.equals("off") || mode.equals("false") || mode.equals("none");
    }

    /**
     * Where the report is looked for: an explicit property wins, otherwise the game directory
     * convention the rest of the bootstrap already uses ({@code <gameDir>/.forbric/}).
     */
    private static Path reportPath(Path gameDir) {
        String override = System.getProperty(PROP_REPORT);
        if (override != null && !override.isBlank()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        if (gameDir == null) {
            return null;
        }
        return gameDir.resolve(".forbric").resolve(GAME_DIR_REPORT).toAbsolutePath().normalize();
    }

    /**
     * The two inputs the report says it used, read out of the report's own header:
     *
     * <pre>
     * * A (`patch_*_output.zip`): `C:\...\patch_62f97393..._output.zip`
     * * B (`applyNeoforgePatches_*_output.zip`): `C:\...\applyNeoforgePatches_ff3ff66b..._output.zip`
     * </pre>
     *
     * <p>Returns {@code null} unless both are present, so a file that merely happens to be named
     * like a report can never be mistaken for one.
     */
    static String[] readReportInputs(Path report) {
        try {
            String a = null;
            String b = null;
            for (String line : Files.readAllLines(report, StandardCharsets.UTF_8)) {
                if (line.startsWith("* A ")) {
                    a = lastBackticked(line);
                } else if (line.startsWith("* B ")) {
                    b = lastBackticked(line);
                }
            }
            return a != null && b != null && !a.isBlank() && !b.isBlank() ? new String[] { a, b } : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The contents of the last backtick pair on the line, or {@code null}. */
    static String lastBackticked(String line) {
        int end = line.lastIndexOf('`');
        if (end <= 0) {
            return null;
        }
        int start = line.lastIndexOf('`', end - 1);
        return start < 0 ? null : line.substring(start + 1, end);
    }

    // ------------------------------------------------------------------ NeoForm chain

    /** The two ends of the NeoForm patch step that produced the deployed jar. */
    static final class Chain {
        final Path pre;
        final Path post;

        Chain(Path pre, Path post) {
            this.pre = pre;
            this.post = post;
        }
    }

    /**
     * Identifies which NeoForm patch step produced {@code runtime}, by walking NeoForm's own
     * component manifests backwards -- the same route {@code OverwriteDiscardScope.resolvePair}
     * takes, reproduced here because the launch path cannot link the offline tool.
     *
     * <p>The deployed jar is matched to a stage output by SHA-256 (candidates are pre-filtered by
     * file size, so at most a handful of jars are hashed). From there the recorded component
     * {@code annotation}s name the upstream outputs; the chain is followed by those names, which
     * is what makes the answer exact rather than a guess. Any break returns {@code null} and the
     * caller reports {@code UNVERIFIED} rather than assuming.
     */
    static Chain chainFor(Path runtime) {
        try {
            Path cache = cacheDir();
            debug("cache=" + cache);
            if (cache == null || !Files.isDirectory(cache)) {
                return null;
            }
            long size = Files.size(runtime);
            String sha = sha256(runtime);

            Path stage = null;
            for (Path candidate : listOutputJars(cache)) {
                debug("candidate stage " + candidate + " size=" + Files.size(candidate) + " wanted=" + size);
                if (Files.size(candidate) != size) {
                    continue;
                }
                if (sha.equals(sha256(candidate))) {
                    stage = candidate;
                    break;
                }
            }
            debug("stage=" + stage);
            if (stage == null) {
                return null;
            }

            String name = stage.getFileName().toString();
            Path stageManifest = manifestFor(cache, name);
            debug("stageManifest=" + stageManifest);
            if (stageManifest == null) {
                return null;
            }
            Map<String, Object> stageMap = readManifest(stageManifest);

            // Two valid anchors: the recompile output itself, or the mergeWithSources output, which
            // is what ModDevGradle's "-merged.jar" artifact is. Both record the sources tree they
            // consumed under a `sources` component; only the recompile one needs the extra hop
            // through the mergeWithSources manifest.
            String transformOutput = null;
            if (name.startsWith("mergeWithSources_")) {
                transformOutput = componentAnnotation(stageMap, "sources");
            } else {
                String sourcesValue = componentValue(stageMap, "sources");
                if (sourcesValue != null) {
                    Path merge = manifestByComponentValue(cache, sourcesValue, "mergeWithSources_", "sources");
                    if (merge == null) {
                        merge = manifestByHashValue(cache, sourcesValue, "mergeWithSources_");
                    }
                    if (merge != null) {
                        transformOutput = componentAnnotation(readManifest(merge), "sources");
                    }
                }
            }
            if (transformOutput == null) {
                return null;
            }
            debug("transformOutput=" + transformOutput);

            // transformSources consumed the applyNeoforgePatches tree: that tree's output zip is B.
            Path bMeta = null;
            String wanted = baseName(transformOutput);
            for (Path meta : listManifests(cache, "transformSources_")) {
                String out = baseName(meta.getFileName().toString().replace(".txt", "_output.zip"));
                if (out.equals(wanted)) {
                    bMeta = meta;
                    break;
                }
            }
            if (bMeta == null) {
                return null;
            }
            Path bRaw = expand(componentAnnotation(readManifest(bMeta), "input"));
            debug("bMeta=" + bMeta + " bRaw=" + bRaw + " exists=" + (bRaw != null && Files.isRegularFile(bRaw)));
            if (bRaw == null || !Files.isRegularFile(bRaw)) {
                return null;
            }
            String bName = baseName(bRaw.toString());

            // The applyNeoforgePatches manifest is the stage that produced B, and NeoForm names a
            // manifest after the same hash as its output file, so B's name names its manifest. The
            // explicit-output fallback covers a manifest that records its output elsewhere.
            //
            // (Note: OverwriteDiscardScope.resolvePair tries, first, to match B's file name
            // against that manifest's `input` annotation -- which is A, not B -- so on this cache
            // its first loop cannot match and its explicit-path fallback is what actually resolves
            // the link. The route below goes straight to the manifest by output name, which is what
            // the chain means. The offline tool is left untouched; its evidence was produced with
            // the fallback route and its answer was correct.)
            Path aMeta = manifestFor(cache, bName);
            if (aMeta == null) {
                for (Path meta : listManifests(cache, "applyNeoforgePatches_")) {
                    Path out = cache.resolve(meta.getFileName().toString().replace(".txt", "_output.zip"));
                    if (Files.isRegularFile(out) && out.toAbsolutePath().normalize()
                            .equals(bRaw.toAbsolutePath().normalize())) {
                        aMeta = meta;
                        break;
                    }
                }
            }
            debug("aMeta=" + aMeta);
            if (aMeta == null) {
                return null;
            }
            Path aRaw = expand(componentAnnotation(readManifest(aMeta), "input"));
            debug("aRaw=" + aRaw + " exists=" + (aRaw != null && Files.isRegularFile(aRaw)));
            if (aRaw == null || !Files.isRegularFile(aRaw)) {
                return null;
            }
            return new Chain(aRaw, bRaw);
        } catch (Throwable t) {
            debug("chainFor failed: " + t);
            return null;
        }
    }

    /** Diagnostics for the chain walk. Off unless {@code -Dforbric.overwriteDiscard.debug=true}. */
    private static void debug(String message) {
        if (Boolean.getBoolean("forbric.overwriteDiscard.debug")) {
            System.out.println("[OVERWRITE-POINTER] " + message);
        }
    }

    static Path cacheDir() {
        String override = System.getProperty(PROP_CACHE);
        if (override != null && !override.isBlank()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        String home = System.getProperty("user.home");
        return home == null ? null
                : Paths.get(home, ".gradle", "caches", "neoformruntime", "intermediate_results");
    }

    private static List<Path> listOutputJars(Path cache) throws Exception {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(cache)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String n = p.getFileName().toString();
                if (n.endsWith("_output.jar") && (n.startsWith("recompile_") || n.startsWith("mergeWithSources_"))) {
                    out.add(p);
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    private static List<Path> listManifests(Path cache, String prefix) throws Exception {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(cache)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String n = p.getFileName().toString();
                if (n.startsWith(prefix) && n.endsWith(".txt")) {
                    out.add(p);
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    private static Path manifestFor(Path cache, String outputName) {
        String txt = outputName.replace("_output.jar", ".txt").replace("_output.zip", ".txt");
        Path p = cache.resolve(txt);
        return Files.isRegularFile(p) ? p : null;
    }

    private static Path manifestByComponentValue(Path cache, String value, String prefix, String comp)
            throws Exception {
        for (Path meta : listManifests(cache, prefix)) {
            if (value.equals(componentValue(readManifest(meta), comp))) {
                return meta;
            }
        }
        return null;
    }

    private static Path manifestByHashValue(Path cache, String value, String prefix) throws Exception {
        Path direct = cache.resolve(prefix + value + ".txt");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        for (Path meta : listManifests(cache, prefix)) {
            Object h = readManifest(meta).get("hashValue");
            if (h instanceof String s && value.equals(s)) {
                return meta;
            }
        }
        return null;
    }

    private static Map<String, Object> readManifest(Path p) {
        try {
            Object parsed = Json.parse(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
            return parsed instanceof Map ? Json.asObject(parsed, "the manifest") : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, Object> component(Map<String, Object> manifest, String name) {
        Object comps = manifest.get("components");
        if (!(comps instanceof Map)) {
            return new LinkedHashMap<>();
        }
        Object c = Json.asObject(comps, "components").get(name);
        return c instanceof Map ? Json.asObject(c, name) : new LinkedHashMap<>();
    }

    private static String componentValue(Map<String, Object> manifest, String name) {
        Object o = component(manifest, name).get("value");
        return o instanceof String s ? s : null;
    }

    private static String componentAnnotation(Map<String, Object> manifest, String name) {
        Object o = component(manifest, name).get("annotation");
        return o instanceof String s ? s : null;
    }

    /** NeoForm records annotation paths with a {@code ~/} home prefix. */
    static Path expand(String raw) {
        if (raw == null) {
            return null;
        }
        String p = raw.startsWith("~/") ? System.getProperty("user.home") + raw.substring(1) : raw;
        return Paths.get(p);
    }

    static String baseName(String path) {
        if (path == null) {
            return "";
        }
        String fn = path.replace('\\', '/');
        int slash = fn.lastIndexOf('/');
        return slash >= 0 ? fn.substring(slash + 1) : fn;
    }

    static String sha256(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(p)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder b = new StringBuilder();
        for (byte x : md.digest()) {
            b.append(String.format("%02X", x));
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ timestamps

    private static final class Artifact {
        final String what;
        final Path path;
        long time;

        Artifact(String what, Path path) {
            this.what = what;
            this.path = path;
        }
    }

    private static Artifact newest(Artifact... artifacts) {
        Artifact best = null;
        for (Artifact a : artifacts) {
            a.time = millis(a.path);
            if (best == null || a.time > best.time) {
                best = a;
            }
        }
        return best;
    }

    static long millis(Path p) {
        try {
            FileTime t = Files.getLastModifiedTime(p);
            return t.toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    static String stamp(long millis) {
        return STAMP.format(Instant.ofEpochMilli(millis));
    }
}
