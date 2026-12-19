package dev.faststartup.selftest;

import dev.faststartup.FastStartupConfig;
import dev.faststartup.cds.CdsSupport;
import dev.faststartup.prefetch.JarPrefetcher;
import dev.faststartup.warm.CandidateList;
import dev.faststartup.warm.ClassWarmer;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Offline proof of the logic that does not need a game process.
 *
 * <p>The important one is {@link #warmDoesNotInitialise()}: it compiles a
 * canary whose static initialiser sets a system property, loads it with exactly
 * the call the warmer uses ({@code Class.forName(name, false, loader)}), and
 * shows the property is still absent. It then loads the same class with
 * {@code initialize=true} and shows the property appears - so the test can
 * distinguish "not initialised" from "the canary is broken".
 */
public final class SelfTest {

    private static int failures = 0;

    public static void main(String[] args) {
        run("warmDoesNotInitialise", SelfTest::warmDoesNotInitialise);
        run("warmCap", SelfTest::warmCap);
        run("warmBudgetZero", SelfTest::warmBudgetZero);
        run("warmFailureIsCountedNotThrown", SelfTest::warmFailureIsCountedNotThrown);
        run("warmTracksTheCanary", SelfTest::warmTracksTheCanary);
        run("warmStopsAtMilestone", SelfTest::warmStopsAtMilestone);
        run("threadSizing", SelfTest::threadSizing);
        run("prefetchByteBudget", SelfTest::prefetchByteBudget);
        run("candidateOrdering", SelfTest::candidateOrdering);
        run("candidateFilters", SelfTest::candidateFilters);
        run("cdsPlan", SelfTest::cdsPlan);
        run("offSwitch", SelfTest::offSwitch);
        System.out.println("SELFTEST " + (failures == 0 ? "PASS" : ("FAIL failures=" + failures)));
        if (failures != 0) {
            System.exit(1);
        }
    }

    private interface Check {
        void run() throws Exception;
    }

    private static void run(String name, Check check) {
        try {
            check.run();
            System.out.println("PASS " + name);
        } catch (Throwable t) {
            failures++;
            System.out.println("FAIL " + name + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void warmDoesNotInitialise() throws Exception {
        Path dir = Files.createTempDirectory("faststartup-selftest");
        Path src = dir.resolve("selftest");
        Files.createDirectories(src);
        Files.writeString(src.resolve("Canary.java"), """
                package selftest;
                public class Canary {
                    static { System.setProperty("faststartup.selftest.canary", "1"); }
                    public static void touch() {}
                }
                """);
        Path out = dir.resolve("classes");
        Files.createDirectories(out);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("no system Java compiler; run selfTest on a JDK");
        }
        int code = compiler.run(null, null, null, "-d", out.toString(), src.resolve("Canary.java").toString());
        if (code != 0) {
            throw new IllegalStateException("canary compile failed: " + code);
        }
        System.clearProperty("faststartup.selftest.canary");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {out.toUri().toURL()},
                SelfTest.class.getClassLoader())) {
            Class.forName("selftest.Canary", false, loader);
            if (System.getProperty("faststartup.selftest.canary") != null) {
                throw new AssertionError("Class.forName(..., false, ...) ran the static initialiser");
            }
            Class.forName("selftest.Canary", true, loader);
            if (!"1".equals(System.getProperty("faststartup.selftest.canary"))) {
                throw new AssertionError("positive control failed: initialize=true did not run it");
            }
        } finally {
            System.clearProperty("faststartup.selftest.canary");
            deleteRecursively(dir);
        }
    }

    private static void warmCap() {
        List<CandidateList.Candidate> candidates = jdkCandidates(20);
        ClassWarmer.Result result = ClassWarmer.warm(candidates, SelfTest.class.getClassLoader(),
                3, 10_000, 2, () -> false, () -> false);
        if (result.considered() != 3) {
            throw new AssertionError("considered=" + result.considered());
        }
        if (result.warmed() > 3) {
            throw new AssertionError("warmed beyond cap: " + result.warmed());
        }
        if (!"cap".equals(result.stoppedBecause()) && result.warmed() < 3) {
            throw new AssertionError("stopped=" + result.stoppedBecause() + " warmed=" + result.warmed());
        }
    }

    private static void warmBudgetZero() {
        ClassWarmer.Result result = ClassWarmer.warm(jdkCandidates(20), SelfTest.class.getClassLoader(),
                20, 0, 2, () -> false, () -> false);
        if (result.warmed() != 0) {
            throw new AssertionError("warmed with zero budget: " + result.warmed());
        }
        if (!"budget".equals(result.stoppedBecause())) {
            throw new AssertionError("stopped=" + result.stoppedBecause());
        }
    }

    private static void warmFailureIsCountedNotThrown() {
        List<CandidateList.Candidate> candidates = new ArrayList<>();
        candidates.add(new CandidateList.Candidate("no.such.Class", 0, "test"));
        candidates.add(new CandidateList.Candidate("java.lang.String", 0, "test"));
        ClassWarmer.Result result = ClassWarmer.warm(candidates, SelfTest.class.getClassLoader(),
                10, 10_000, 1, () -> false, () -> false);
        if (result.failed() != 1 || result.warmed() != 1) {
            throw new AssertionError("failed=" + result.failed() + " warmed=" + result.warmed());
        }
    }

    private static void warmTracksTheCanary() {
        List<CandidateList.Candidate> candidates = new ArrayList<>();
        candidates.add(new CandidateList.Candidate("java.lang.String", 0, "test"));
        candidates.add(new CandidateList.Candidate("java.lang.Integer", 0, "test"));
        ClassWarmer.Result result = ClassWarmer.warm(candidates, SelfTest.class.getClassLoader(),
                10, 10_000, 1, () -> false, () -> false, "java.lang.Integer");
        if (!result.canaryWarmed()) {
            throw new AssertionError("tracked class was not recorded as warmed");
        }
    }

    private static void warmStopsAtMilestone() {
        List<CandidateList.Candidate> candidates = jdkCandidates(20);
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        ClassWarmer.Result result = ClassWarmer.warm(candidates, SelfTest.class.getClassLoader(),
                20, 10_000, 1, () -> checks.incrementAndGet() > 1, () -> false);
        if (!"milestone".equals(result.stoppedBecause())) {
            throw new AssertionError("stopped=" + result.stoppedBecause());
        }
        if (result.warmed() < 1 || result.warmed() > 2) {
            throw new AssertionError("warmed=" + result.warmed());
        }
    }

    private static void threadSizing() {
        int[][] expected = {{1, 2}, {2, 2}, {3, 2}, {4, 3}, {5, 4}, {8, 4}, {32, 4}};
        for (int[] pair : expected) {
            int actual = FastStartupConfig.boundedThreadsFor(pair[0]);
            if (actual != pair[1]) {
                throw new AssertionError("cores=" + pair[0] + " expected=" + pair[1] + " actual=" + actual);
            }
        }
    }

    private static void prefetchByteBudget() throws Exception {
        Path dir = Files.createTempDirectory("faststartup-prefetch");
        try {
            Path file = dir.resolve("dummy.jar");
            byte[] data = new byte[1024 * 1024];
            Files.write(file, data);
            long budget = 100_000L;
            JarPrefetcher.Result result = JarPrefetcher.run(List.of(file), budget, 2, () -> false);
            long tolerance = 64L * 1024L * 2L;
            if (result.bytes() <= 0) {
                throw new AssertionError("read nothing");
            }
            if (result.bytes() > budget + tolerance) {
                throw new AssertionError("read beyond budget: " + result.bytes());
            }
            if (result.files() != 1) {
                throw new AssertionError("files=" + result.files());
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    private static void candidateOrdering() {
        int client = CandidateList.gamePriority("net/minecraft/client/Minecraft");
        int blaze = CandidateList.gamePriority("com/mojang/blaze3d/Blaze3D");
        int root = CandidateList.gamePriority("net/minecraft/SharedConstants");
        int core = CandidateList.gamePriority("net/minecraft/core/Registry");
        int other = CandidateList.gamePriority("net/minecraft/advancements/Advancement");
        if (!(client < blaze && blaze < root && root < core && core < other)) {
            throw new AssertionError("order: " + client + "," + blaze + "," + root + "," + core + "," + other);
        }
        if (CandidateList.gamePriority("org/example/Thing") != -1) {
            throw new AssertionError("non-game class got a priority");
        }
        List<CandidateList.Candidate> list = new ArrayList<>(List.of(
                new CandidateList.Candidate("z.mod.Class", CandidateList.P_MOD, "mod"),
                new CandidateList.Candidate("net.minecraft.client.Minecraft", CandidateList.P_GAME_CLIENT, "game"),
                new CandidateList.Candidate("net.neoforged.fml.Loader", CandidateList.P_LOADER, "loader")));
        list.sort(Comparator.comparingInt(CandidateList.Candidate::priority)
                .thenComparing(CandidateList.Candidate::className));
        if (!list.get(0).source().equals("loader") || !list.get(1).source().equals("game")
                || !list.get(2).source().equals("mod")) {
            throw new AssertionError("order: " + list);
        }
    }

    private static void candidateFilters() {
        if (CandidateList.modClassAllowed("dev/faststartup/FastStartupMod")) {
            throw new AssertionError("own mod class allowed");
        }
        if (CandidateList.modClassAllowed("com/example/mixin/ThingMixin")) {
            throw new AssertionError("mixin class allowed");
        }
        if (!CandidateList.modClassAllowed("com/example/Addon")) {
            throw new AssertionError("ordinary mod class rejected");
        }
        if (!CandidateList.loaderPrefix("net/neoforged/fml/loading/FMLLoader")) {
            throw new AssertionError("loader prefix rejected");
        }
        if (CandidateList.loaderPrefix("net/minecraft/Util")) {
            throw new AssertionError("game class accepted as loader");
        }
    }

    private static void cdsPlan() {
        Path archive = Path.of("build", "faststartup", "profile.jsa").toAbsolutePath();
        List<String> argv = new ArrayList<>(List.of(
                "-Xmx2G",
                "-XX:SharedArchiveFile=old.jsa",
                "-cp", "a.jar;b.jar",
                "net.neoforged.fml.startup.Client",
                "--gameDir", "dir with space"));
        CdsSupport.Plan plan = CdsSupport.buildPlanFrom(archive, "java", argv, true);
        if (!plan.generateArgv().get(0).startsWith("-XX:ArchiveClassesAtExit=")) {
            throw new AssertionError("generate argv: " + plan.generateArgv());
        }
        if (plan.generateArgv().stream().anyMatch(a -> a.startsWith("-XX:SharedArchiveFile"))) {
            throw new AssertionError("old archive flag not stripped");
        }
        if (!plan.generateArgv().contains("net.neoforged.fml.startup.Client")) {
            throw new AssertionError("main class missing");
        }
        if (!plan.useJvmArg().startsWith("-XX:SharedArchiveFile=")) {
            throw new AssertionError("use arg: " + plan.useJvmArg());
        }
        if (!plan.generateCommandLine().contains("\"dir with space\"")) {
            throw new AssertionError("quoting: " + plan.generateCommandLine());
        }

        CdsSupport.Plan noCp = CdsSupport.buildPlanFrom(archive, "java", List.of(
                "net.neoforged.fml.startup.Client", "--gameDir", "x"), true);
        CdsSupport.Plan normalized = CdsSupport.normalizeClassPath(noCp, "a.jar;b.jar",
                "net.neoforged.fml.startup.Client --gameDir x");
        int cpIndex = normalized.generateArgv().indexOf("-cp");
        if (cpIndex < 0 || !normalized.generateArgv().get(cpIndex + 1).equals("a.jar;b.jar")) {
            throw new AssertionError("classpath not restored: " + normalized.generateArgv());
        }
        long mainCount = normalized.generateArgv().stream()
                .filter(a -> a.equals("net.neoforged.fml.startup.Client")).count();
        if (mainCount != 1) {
            throw new AssertionError("main class duplicated: " + normalized.generateArgv());
        }
    }

    private static void offSwitch() {
        String previous = System.getProperty("faststartup.enabled");
        try {
            System.setProperty("faststartup.enabled", "false");
            if (FastStartupConfig.enabled()) {
                throw new AssertionError("off switch ignored");
            }
        } finally {
            if (previous == null) {
                System.clearProperty("faststartup.enabled");
            } else {
                System.setProperty("faststartup.enabled", previous);
            }
        }
    }

    private static List<CandidateList.Candidate> jdkCandidates(int count) {
        String[] names = {
                "java.lang.Object", "java.lang.String", "java.lang.Integer", "java.lang.Long",
                "java.util.List", "java.util.Map", "java.util.ArrayList", "java.util.HashMap",
                "java.util.Set", "java.util.HashSet", "java.util.Optional", "java.util.Objects",
                "java.util.function.Supplier", "java.util.function.Consumer", "java.util.concurrent.TimeUnit",
                "java.nio.file.Path", "java.nio.file.Files", "java.io.File", "java.net.URI", "java.math.BigDecimal"
        };
        List<CandidateList.Candidate> list = new ArrayList<>();
        for (int i = 0; i < Math.min(count, names.length); i++) {
            list.add(new CandidateList.Candidate(names[i], 0, "jdk"));
        }
        return list;
    }

    private static void deleteRecursively(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
