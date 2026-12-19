package dev.faststartup.selftest;

import dev.faststartup.warm.CandidateList;
import java.nio.file.Path;

/**
 * Prints what the candidate discovery would see for a real game jar and mods
 * directory, without starting a game or loading a single class. Used to record
 * the denominator for the README and to check the ordering counts.
 *
 * <p>Usage: {@code DiscoveryProbe <gameJar> <modsDir> [includeMods]}
 */
public final class DiscoveryProbe {

    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("usage: DiscoveryProbe <gameJar> <modsDir> [includeMods]");
            System.exit(2);
        }
        Path gameJar = args[0].isEmpty() ? null : Path.of(args[0]);
        Path modsDir = args[1].isEmpty() ? null : Path.of(args[1]);
        boolean includeMods = args.length < 3 || Boolean.parseBoolean(args[2]);
        long started = System.nanoTime();
        CandidateList.Discovery discovery = CandidateList.discover(gameJar, "", modsDir, includeMods);
        long ms = (System.nanoTime() - started) / 1_000_000L;
        int[] byPriority = new int[220];
        for (CandidateList.Candidate candidate : discovery.candidates()) {
            int priority = Math.max(0, Math.min(byPriority.length - 1, candidate.priority() + 10));
            byPriority[priority]++;
        }
        System.out.println("gameJar=" + discovery.gameJar());
        System.out.println("modsDir=" + modsDir);
        System.out.println("total=" + discovery.candidates().size()
                + " loader=" + discovery.loaderCount()
                + " game=" + discovery.gameCount()
                + " mods=" + discovery.modCount()
                + " discoveryMs=" + ms);
        System.out.println("first5=" + discovery.candidates().subList(0, Math.min(5, discovery.candidates().size()))
                .stream().map(CandidateList.Candidate::className).toList());
        System.out.println("last5=" + discovery.candidates()
                .subList(Math.max(0, discovery.candidates().size() - 5), discovery.candidates().size())
                .stream().map(CandidateList.Candidate::className).toList());
        StringBuilder sb = new StringBuilder("priorityCounts ");
        for (int i = 0; i < byPriority.length; i++) {
            if (byPriority[i] > 0) {
                sb.append(i - 10).append('=').append(byPriority[i]).append(' ');
            }
        }
        System.out.println(sb.toString().trim());
    }

    private DiscoveryProbe() {}
}
