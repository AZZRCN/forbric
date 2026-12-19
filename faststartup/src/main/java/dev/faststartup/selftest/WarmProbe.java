package dev.faststartup.selftest;

import dev.faststartup.warm.CandidateList;
import dev.faststartup.warm.ClassWarmer;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline rehearsal of the real warm phase: reads the classpath out of a real
 * launch-command.txt, discovers candidates from the real game jar and mods dir,
 * warms them through a URLClassLoader over that classpath, and then forces the
 * canary's initialiser to show the negative/positive control in one process.
 *
 * <p>This is not a game launch and cannot prove game behaviour; it proves the
 * warm pipeline, its bounds and its no-initialisation rule against the real
 * class files.
 *
 * <p>Usage: {@code WarmProbe <launch-command.txt> <modsDir> [maxClasses] [budgetMs] [threads]}
 */
public final class WarmProbe {

    private static final Pattern CP = Pattern.compile("\\s-cp\\s+(\\S+)");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("usage: WarmProbe <launch-command.txt> <modsDir> [maxClasses] [budgetMs] [threads]");
            System.exit(2);
        }
        String command = Files.readString(Path.of(args[0]));
        Matcher matcher = CP.matcher(command);
        if (!matcher.find()) {
            throw new IllegalStateException("no -cp in " + args[0]);
        }
        String classPath = matcher.group(1);
        Path modsDir = Path.of(args[1]);
        int maxClasses = args.length > 2 ? Integer.parseInt(args[2]) : 6000;
        long budgetMs = args.length > 3 ? Long.parseLong(args[3]) : 3000L;
        int threads = args.length > 4 ? Integer.parseInt(args[4]) : 4;

        List<URL> urls = new ArrayList<>();
        for (String entry : classPath.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!entry.isBlank()) {
                urls.add(Path.of(entry).toUri().toURL());
            }
        }
        List<Path> modJars = new ArrayList<>();
        try (var stream = Files.list(modsDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().forEach(modJars::add);
        }
        for (Path jar : modJars) {
            urls.add(jar.toUri().toURL());
        }
        if (args.length > 5 && !args[5].isBlank()) {
            urls.add(Path.of(args[5]).toUri().toURL());
        }

        Path gameJar = null;
        for (String entry : classPath.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (entry.contains("versions") || entry.toLowerCase(java.util.Locale.ROOT).contains("minecraft-client-patched")) {
                gameJar = Path.of(entry);
                break;
            }
        }
        CandidateList.Discovery discovery = CandidateList.discover(gameJar, classPath, modsDir, true);
        List<CandidateList.Candidate> candidates = new ArrayList<>(discovery.candidates());
        candidates.add(new CandidateList.Candidate("dev.faststartup.probe.InitCanary",
                CandidateList.P_CANARY, "canary"));
        candidates.sort(Comparator.comparingInt(CandidateList.Candidate::priority)
                .thenComparing(CandidateList.Candidate::className));

        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]),
                ClassLoader.getPlatformClassLoader())) {
            // Prove the canary is reachable through this loader before warming.
            Class.forName("dev.faststartup.probe.InitCanary", false, loader);
            Class<?> canaryState = Class.forName("dev.faststartup.probe.CanaryState", false, loader);
            boolean before = canaryState.getField("initialised").getBoolean(null);

            ClassWarmer.Result result = ClassWarmer.warm(candidates, loader, maxClasses, budgetMs, threads,
                    () -> false, () -> before, "dev.faststartup.probe.InitCanary");

            boolean afterWarm = canaryState.getField("initialised").getBoolean(null);
            System.out.println("WARMPROBE candidates=" + candidates.size()
                    + " loader=" + discovery.loaderCount()
                    + " game=" + discovery.gameCount()
                    + " mods=" + discovery.modCount()
                    + " discoveryMs=" + discovery.ms()
                    + " warmed=" + result.warmed()
                    + " failed=" + result.failed()
                    + " considered=" + result.considered()
                    + " warmMs=" + result.warmMs()
                    + " threads=" + result.threads()
                    + " stopped=" + result.stoppedBecause()
                    + " canaryWarmed=" + result.canaryWarmed()
                    + " canaryInitialisedAfterWarm=" + afterWarm);

            // Positive control in the same loader.
            Class.forName("dev.faststartup.probe.InitCanary", true, loader);
            boolean afterForce = canaryState.getField("initialised").getBoolean(null);
            System.out.println("WARMPROBE_FORCE canaryInitialisedAfterForceInit=" + afterForce);
            if (afterWarm || !afterForce) {
                System.out.println("WARMPROBE FAIL: no-initialisation rule not demonstrated");
                System.exit(1);
            }
        }
    }

    private WarmProbe() {}
}
