package dev.faststartup.selftest;

import dev.faststartup.warm.CandidateList;
import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Counts, from the JVM's own {@code -Xlog:class+load} file, how many of the
 * mod's candidate classes were still loaded cold after the warm phase ended.
 *
 * <p>This is measurement only: it re-runs the same candidate discovery the mod
 * used, so the denominator is the real set, not a guess. It does not load a
 * Minecraft class. The warm end is the {@code uptimeMs} the mod logged on its
 * {@code FASTSTARTUP_WARM} record, which is the same JVM uptime clock the JDK
 * prints in the class-load log.
 */
public final class ColdLoadReport {

    private static final Pattern LOAD = Pattern.compile(
            "^\\[(\\d+(?:[.,]\\d+)?)s\\]\\[info\\]\\[class,load\\]\\s+(\\S+)");

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.out.println("usage: ColdLoadReport <xlog> <warmEndMs> <gameJar> <modsDir> [includeMods]");
            System.exit(2);
        }
        Path xlog = Path.of(args[0]);
        double warmEndMs = Double.parseDouble(args[1]);
        Path gameJar = args[2].isEmpty() ? null : Path.of(args[2]);
        Path modsDir = args[3].isEmpty() ? null : Path.of(args[3]);
        boolean includeMods = args.length < 5 || Boolean.parseBoolean(args[4]);

        CandidateList.Discovery discovery = CandidateList.discover(gameJar, "", modsDir, includeMods);
        Set<String> candidates = new LinkedHashSet<>();
        for (CandidateList.Candidate candidate : discovery.candidates()) {
            candidates.add(candidate.className());
        }

        long total = 0;
        long totalAfter = 0;
        long candidateAtOrBefore = 0;
        long candidateAfter = 0;
        Set<String> distinctCandidates = new LinkedHashSet<>();
        Set<String> coldAfterCandidates = new LinkedHashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(xlog, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher m = LOAD.matcher(line);
                if (!m.find()) {
                    continue;
                }
                total++;
                double uptimeMs = Double.parseDouble(m.group(1).replace(',', '.')) * 1000.0;
                String name = m.group(2);
                boolean isCandidate = candidates.contains(name);
                if (uptimeMs > warmEndMs) {
                    totalAfter++;
                }
                if (isCandidate) {
                    distinctCandidates.add(name);
                    if (uptimeMs <= warmEndMs) {
                        candidateAtOrBefore++;
                    } else {
                        candidateAfter++;
                        if (coldAfterCandidates.size() < 25) {
                            coldAfterCandidates.add(name);
                        }
                    }
                }
            }
        }

        System.out.println("candidateSet=" + candidates.size()
                + " gameJar=" + (gameJar == null ? "none" : gameJar)
                + " modsDir=" + (modsDir == null ? "none" : modsDir));
        System.out.println("COLDLOAD totalClassLoads=" + total
                + " totalClassLoadsAfterWarmEnd=" + totalAfter
                + " candidateLoadsAtOrBeforeWarmEnd=" + candidateAtOrBefore
                + " candidateClassesLoadedColdAfterWarmEnd=" + candidateAfter
                + " distinctCandidatesSeen=" + distinctCandidates.size()
                + " warmEndMs=" + warmEndMs);
        if (!coldAfterCandidates.isEmpty()) {
            System.out.println("cold-after-warm sample: " + String.join(", ", new ArrayList<>(coldAfterCandidates)));
        }
        Path out = Path.of(System.getProperty("user.dir"), "build", "faststartup",
                "coldload-" + Long.toHexString(System.nanoTime()) + ".json");
        try {
            Files.createDirectories(out.getParent());
            String json = "{\"candidateSet\":" + candidates.size()
                    + ",\"totalClassLoads\":" + total
                    + ",\"totalClassLoadsAfterWarmEnd\":" + totalAfter
                    + ",\"candidateLoadsAtOrBeforeWarmEnd\":" + candidateAtOrBefore
                    + ",\"candidateClassesLoadedColdAfterWarmEnd\":" + candidateAfter
                    + ",\"warmEndMs\":" + warmEndMs + "}";
            Files.writeString(out, json);
            System.out.println("written=" + out);
        } catch (Throwable ignored) {
        }
    }

    private ColdLoadReport() {}
}
