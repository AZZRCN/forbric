package dev.toolkit.core.reload;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The targeted-reload decision: given a changed set of resource paths, which
 * listeners must run, and is the answer trustworthy?
 *
 * <h2>The rule, stated once</h2>
 *
 * <ol>
 *   <li>Every changed path is normalised and matched against the observed map -
 *       exact resource first, then a directory the listener enumerated. A match by
 *       directory is still a match: the listener asked the resource manager for
 *       that whole directory, so a file added there is data it would have read.</li>
 *   <li>If <b>any</b> changed path matches no listener - including paths that were
 *       only ever seen on unattributed threads - the plan falls back to a full
 *       reload and says which paths and why. A path the map does not know is
 *       never skipped.</li>
 *   <li>The affected listeners are closed over the observed listener-to-listener
 *       edges, in both directions. A consumer needs its producer's shared state;
 *       a producer that re-uploads a texture needs its consumers to re-derive.
 *       Skipping either side would leave stale state, which is worse than slow.</li>
 *   <li>If the closure turns out to cover every registered listener, the plan
 *       reports that too: running "all listeners" through the targeted path is not
 *       a speed-up, so the caller may as well use the full path.</li>
 * </ol>
 */
public final class ReloadTargeting {

    /** One decision. {@code fallback} is true when the caller must do a full reload. */
    public record Plan(boolean fallback, String reason, boolean coversAll,
                       List<String> run, List<String> skipped,
                       List<String> changed, List<String> matchedExact,
                       List<String> matchedByDirectory, List<String> unknown,
                       int seedCount, List<String> conservativeIncludes) {

        public boolean targeted() {
            return !this.fallback;
        }

        public String summary() {
            if (this.fallback) {
                return "FULL (fallback: " + this.reason + ")";
            }
            return "TARGETED " + this.run.size() + "/" + (this.run.size() + this.skipped.size())
                    + " listeners";
        }
    }

    private ReloadTargeting() {}

    /**
     * Computes the plan for a changed set. Never returns {@code null}: an empty
     * change set and an empty map both produce a fallback with a named reason.
     */
    public static Plan plan(ResourceDependencyMap map, Collection<String> changedPaths) {
        List<String> changed = new ArrayList<>();
        List<String> unparsable = new ArrayList<>();
        if (changedPaths != null) {
            for (String raw : changedPaths) {
                String normalised = ResourcePaths.normalise(raw);
                if (normalised == null) {
                    if (raw != null && !raw.isBlank()) {
                        unparsable.add(raw.trim());
                    }
                    continue;
                }
                if (!changed.contains(normalised)) {
                    changed.add(normalised);
                }
            }
        }
        if (changed.isEmpty() && unparsable.isEmpty()) {
            return new Plan(true, "no changed resource paths were given", false,
                    List.of(), map.listenerNames(), List.of(), List.of(), List.of(), List.of(), 0,
                    List.of());
        }

        LinkedHashSet<String> seeds = new LinkedHashSet<>();
        List<String> matchedExact = new ArrayList<>();
        List<String> matchedByDirectory = new ArrayList<>();
        List<String> unknown = new ArrayList<>(unparsable);
        for (String path : changed) {
            boolean exact = false;
            boolean byDirectory = false;
            // Exact reads and directory enumeration are both real dependencies, and
            // both must count even when the other also matched.
            for (String listener : map.listenerNames()) {
                ResourceDependencyMap.Reads reads = map.reads(listener);
                if (reads == null) {
                    continue;
                }
                if (reads.resources().contains(path)) {
                    seeds.add(listener);
                    exact = true;
                }
            }
            for (String listener : map.listenerNames()) {
                ResourceDependencyMap.Reads reads = map.reads(listener);
                if (reads == null) {
                    continue;
                }
                for (String directory : reads.directories()) {
                    if (ResourcePaths.underDirectory(path, directory)) {
                        seeds.add(listener);
                        byDirectory = true;
                        break;
                    }
                }
            }
            if (exact) {
                matchedExact.add(path);
            } else if (byDirectory) {
                matchedByDirectory.add(path);
            } else {
                // Either a genuine unknown or a path only seen without a listener
                // key; both force a full reload, the reason distinguishes them.
                unknown.add(path);
            }
        }
        if (!unknown.isEmpty()) {
            String reason = unattributedOnly(map, unknown)
                    ? "the map saw these paths read only on unattributed threads: " + String.join(", ", unknown)
                    : "not in the dependency map: " + String.join(", ", unknown);
            return new Plan(true, reason, false, map.listenerNames(), List.of(),
                    changed, matchedExact, matchedByDirectory, unknown, seeds.size(), List.of());
        }
        if (seeds.isEmpty()) {
            return new Plan(true, "no listener matched the changed paths", false,
                    List.of(), map.listenerNames(), changed, matchedExact, matchedByDirectory,
                    List.of(), 0, List.of());
        }
        if (!map.edgeScanComplete()) {
            return new Plan(true, "the listener-to-listener edge scan was incomplete, so the"
                    + " transitive closure cannot be trusted", false,
                    map.listenerNames(), List.of(), changed, matchedExact, matchedByDirectory,
                    List.of(), seeds.size(), List.of());
        }

        // Transitive closure over the observed listener-to-listener edges.
        List<String> order = map.listenerNames();
        LinkedHashSet<String> affected = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            if (!affected.add(current)) {
                continue;
            }
            SortedSet<String> neighbours = new TreeSet<>(map.neighbours(current));
            for (String neighbour : neighbours) {
                if (!affected.contains(neighbour)) {
                    queue.addLast(neighbour);
                }
            }
        }
        List<String> run = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        // A listener this map observed reading nothing is not evidence of
        // independence: it may be a pure consumer of another listener's output
        // (EntityRenderDispatcher, ObjLoader, LevelExtractor and a mod lambda read
        // nothing in this version). The map has no basis to skip it, so it runs.
        List<String> conservative = new ArrayList<>();
        for (String listener : order) {
            ResourceDependencyMap.Reads reads = map.reads(listener);
            if (reads != null && reads.readCalls() == 0 && !affected.contains(listener)) {
                affected.add(listener);
                conservative.add(listener);
            }
        }
        for (String listener : order) {
            if (affected.contains(listener)) {
                run.add(listener);
            } else {
                skipped.add(listener);
            }
        }
        boolean coversAll = run.size() >= order.size() && !order.isEmpty();
        if (coversAll) {
            return new Plan(true, "the closure covers all " + order.size()
                    + " listeners, so a full reload is the same work", true,
                    run, skipped, changed, matchedExact, matchedByDirectory, List.of(),
                    seeds.size(), conservative);
        }
        return new Plan(false, "", false, run, skipped, changed, matchedExact,
                matchedByDirectory, List.of(), seeds.size(), conservative);
    }

    /**
     * Adds the listeners the map never saw read anything to the run set.
     *
     * <p>A listener with no observed reads is not evidence of independence: it may
     * be a pure consumer of another listener's output
     * ({@code EntityRenderDispatcher}, {@code BlockEntityRenderDispatcher},
     * {@code ObjLoader}, {@code LevelExtractor} and a mod lambda all read nothing in
     * this version). The map has no basis to say such a listener is unaffected, so
     * it always runs; the measured targeted time includes it. This is a
     * conservative direction only - it can add work, never skip state that might be
     * stale.
     */
    public static Plan includeUnmapped(Plan plan, Collection<String> registryNames) {
        if (plan.fallback() || registryNames == null) {
            return plan;
        }
        List<String> run = new ArrayList<>(plan.run());
        List<String> included = new ArrayList<>();
        for (String listener : registryNames) {
            if (!run.contains(listener) && !plan.skipped().contains(listener)) {
                // Not in the map at all: never observed reading a resource.
                run.add(listener);
                included.add(listener);
            }
        }
        if (included.isEmpty()) {
            return plan;
        }
        List<String> conservative = new ArrayList<>(plan.conservativeIncludes());
        conservative.addAll(included);
        List<String> order = new ArrayList<>(registryNames);
        List<String> orderedRun = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (String listener : order) {
            if (run.contains(listener)) {
                orderedRun.add(listener);
            } else {
                skipped.add(listener);
            }
        }
        return new Plan(false, plan.reason(), false, orderedRun, skipped, plan.changed(),
                plan.matchedExact(), plan.matchedByDirectory(), plan.unknown(),
                plan.seedCount(), conservative);
    }

    private static boolean unattributedOnly(ResourceDependencyMap map, List<String> unknown) {
        if (map.unattributedResources().isEmpty() && map.unattributedDirectories().isEmpty()) {
            return false;
        }
        for (String path : unknown) {
            if (!map.unattributedResources().contains(path) && !underUnattributedDirectory(map, path)) {
                return false;
            }
        }
        return true;
    }

    private static boolean underUnattributedDirectory(ResourceDependencyMap map, String path) {
        for (String directory : map.unattributedDirectories()) {
            if (ResourcePaths.underDirectory(path, directory)) {
                return true;
            }
        }
        return false;
    }

    /** Per-listener read sets as a string map, for evidence reports. */
    public static Map<String, Set<String>> resourceIndex(ResourceDependencyMap map) {
        Map<String, Set<String>> index = new java.util.LinkedHashMap<>();
        for (String listener : map.listenerNames()) {
            ResourceDependencyMap.Reads reads = map.reads(listener);
            index.put(listener, reads == null ? Set.of() : reads.resources());
        }
        return index;
    }

    /** The union of every exact resource id the map saw, for the UI's disclosure. */
    public static Set<String> knownResources(ResourceDependencyMap map) {
        Set<String> all = new TreeSet<>();
        for (String listener : map.listenerNames()) {
            ResourceDependencyMap.Reads reads = map.reads(listener);
            if (reads != null) {
                all.addAll(reads.resources());
            }
        }
        all.addAll(map.unattributedResources());
        return all;
    }
}
