package dev.toolkit.core.reload;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What each reload listener actually read, built by observation.
 *
 * <p>During one real {@code Minecraft.reloadResourcePacks()} every registered
 * listener is wrapped in a delegating listener whose two executors mark the
 * calling thread with that listener's key; a {@code ResourceManager} wrapper in
 * front of the real manager records every {@code getResource},
 * {@code getResourceStack}, {@code listResources}, {@code listResourceStacks},
 * {@code getNamespaces} and {@code listPacks} call. Reads that happen on a thread
 * that carries no listener key are recorded in a separate
 * <em>unattributed</em> bucket, and a changed path that only appears there forces
 * a full reload - the map never claims an attribution it does not have.
 *
 * <p>Listener-to-listener edges are established from the version's own shared
 * reload state: a listener class that declares a static
 * {@code PreparableReloadListener.StateKey} publishes that key in
 * {@code prepareSharedState}, and a listener class whose own class file references
 * the publishing class and the key's field name reads it. The scan is
 * conservative - a false positive only adds a listener to the closure.
 *
 * <p>This class is deliberately free of any game import so the closure, the
 * fallback rules and the serialisation can be tested in a plain JVM.
 */
public final class ResourceDependencyMap {

    /** Bumped when the JSON shape changes; an unknown version is refused. */
    public static final int FORMAT = 1;

    /** One listener's observed reads. Insertion order is registration order. */
    public static final class Reads {
        private final String listener;
        private String className;
        private final SortedSet<String> resources = new TreeSet<>();
        private final SortedSet<String> directories = new TreeSet<>();
        private final SortedSet<String> namespaces = new TreeSet<>();
        private int packLists;
        private int readCalls;

        Reads(String listener, String className) {
            this.listener = listener;
            this.className = className == null ? "" : className;
        }

        public String listener() {
            return this.listener;
        }

        public String className() {
            return this.className;
        }

        public Set<String> resources() {
            return Collections.unmodifiableSortedSet(this.resources);
        }

        public Set<String> directories() {
            return Collections.unmodifiableSortedSet(this.directories);
        }

        public Set<String> namespaces() {
            return Collections.unmodifiableSortedSet(this.namespaces);
        }

        public int packLists() {
            return this.packLists;
        }

        public int readCalls() {
            return this.readCalls;
        }
    }

    private final LinkedHashMap<String, Reads> listeners = new LinkedHashMap<>();
    private final TreeMap<String, SortedSet<String>> edges = new TreeMap<>();
    private final SortedSet<String> unattributedResources = new TreeSet<>();
    private final SortedSet<String> unattributedDirectories = new TreeSet<>();
    private int unattributedReads;
    private long buildMillis;
    private long reloadMillis;
    private int registryListeners;
    private int edgesEstablishedFromBytecode;
    private boolean edgeScanComplete = true;
    private final List<String> edgeScanNotes = new ArrayList<>();
    private String gameVersion = "";

    public ResourceDependencyMap() {}

    // ------------------------------------------------------------------ recording

    public synchronized Reads listener(String listener, String className) {
        Reads reads = this.listeners.get(listener);
        if (reads == null) {
            reads = new Reads(listener, className);
            this.listeners.put(listener, reads);
        } else if (reads.className().isEmpty() && className != null && !className.isEmpty()) {
            // Recording a read can create the bucket before the caller supplies the
            // class name; the name is filled in as soon as it is known.
            reads.className = className;
        }
        return reads;
    }

    /** A listener read one exact resource. */
    public synchronized void resource(String listener, String resourceId) {
        Reads reads = listener(listener, "");
        reads.resources.add(resourceId);
        reads.readCalls++;
    }

    /** A listener enumerated a directory; it depends on the directory, not only its files. */
    public synchronized void directory(String listener, String directory) {
        Reads reads = listener(listener, "");
        reads.directories.add(directory);
        reads.readCalls++;
    }

    /** A listener asked for every namespace. */
    public synchronized void namespaces(String listener, Set<String> namespaceSet) {
        Reads reads = listener(listener, "");
        reads.namespaces.addAll(namespaceSet);
        reads.readCalls++;
    }

    /** A listener enumerated the pack list (pack metadata is data too). */
    public synchronized void packList(String listener) {
        Reads reads = listener(listener, "");
        reads.packLists++;
        reads.readCalls++;
    }

    /** A read on a thread with no listener key: recorded, never attributed. */
    public synchronized void unattributed(String resourceId) {
        this.unattributedResources.add(resourceId);
        this.unattributedReads++;
    }

    public synchronized void unattributedDirectory(String directory) {
        this.unattributedDirectories.add(directory);
        this.unattributedReads++;
    }

    /** Adds an undirected listener dependency. */
    public synchronized void edge(String a, String b) {
        if (a == null || b == null || a.equals(b)) {
            return;
        }
        this.edges.computeIfAbsent(a, key -> new TreeSet<>()).add(b);
        this.edges.computeIfAbsent(b, key -> new TreeSet<>()).add(a);
    }

    public void buildMillis(long millis) {
        this.buildMillis = millis;
    }

    public void reloadMillis(long millis) {
        this.reloadMillis = millis;
    }

    public void registryListeners(int count) {
        this.registryListeners = count;
    }

    public void edgesEstablishedFromBytecode(int count) {
        this.edgesEstablishedFromBytecode = count;
    }

    /**
     * Marks the listener-edge scan as incomplete. An incomplete edge scan means
     * the transitive closure cannot be trusted, so targeting refuses.
     */
    public synchronized void edgeScanIncomplete(String note) {
        this.edgeScanComplete = false;
        if (note != null) {
            this.edgeScanNotes.add(note);
        }
    }

    public boolean edgeScanComplete() {
        return this.edgeScanComplete;
    }

    public List<String> edgeScanNotes() {
        return List.copyOf(this.edgeScanNotes);
    }

    public void gameVersion(String version) {
        this.gameVersion = version == null ? "" : version;
    }

    // -------------------------------------------------------------------- queries

    public int listenerCount() {
        return this.listeners.size();
    }

    public List<String> listenerNames() {
        return List.copyOf(this.listeners.keySet());
    }

    public Reads reads(String listener) {
        return this.listeners.get(listener);
    }

    public Set<String> neighbours(String listener) {
        return this.edges.getOrDefault(listener, Collections.emptySortedSet());
    }

    public Map<String, SortedSet<String>> edgeMap() {
        return Collections.unmodifiableMap(this.edges);
    }

    /** Distinct resource ids read by at least one listener. */
    public int resourcesRecorded() {
        Set<String> distinct = new LinkedHashSet<>();
        for (Reads reads : this.listeners.values()) {
            distinct.addAll(reads.resources);
        }
        return distinct.size();
    }

    public int directoriesRecorded() {
        Set<String> distinct = new LinkedHashSet<>();
        for (Reads reads : this.listeners.values()) {
            distinct.addAll(reads.directories);
        }
        return distinct.size();
    }

    public int readCalls() {
        int calls = 0;
        for (Reads reads : this.listeners.values()) {
            calls += reads.readCalls;
        }
        return calls;
    }

    public int unattributedReads() {
        return this.unattributedReads;
    }

    public Set<String> unattributedResources() {
        return Collections.unmodifiableSortedSet(this.unattributedResources);
    }

    public Set<String> unattributedDirectories() {
        return Collections.unmodifiableSortedSet(this.unattributedDirectories);
    }

    public int edgeCount() {
        int directed = 0;
        for (SortedSet<String> set : this.edges.values()) {
            directed += set.size();
        }
        return directed / 2;
    }

    public int edgesEstablishedFromBytecode() {
        return this.edgesEstablishedFromBytecode;
    }

    public long buildMillis() {
        return this.buildMillis;
    }

    public long reloadMillis() {
        return this.reloadMillis;
    }

    public int registryListeners() {
        return this.registryListeners;
    }

    public String gameVersion() {
        return this.gameVersion;
    }

    public synchronized String statsLine() {
        return "map{listeners=" + this.listeners.size() + "/" + this.registryListeners
                + ", resources=" + resourcesRecorded() + ", directories=" + directoriesRecorded()
                + ", reads=" + readCalls() + ", edges=" + edgeCount()
                + ", unattributed=" + this.unattributedReads
                + ", buildMs=" + this.buildMillis + "}";
    }

    // ------------------------------------------------------------ serialisation

    public synchronized String toJson() {
        JsonObject root = new JsonObject();
        root.addProperty("format", FORMAT);
        root.addProperty("gameVersion", this.gameVersion);
        root.addProperty("registryListeners", this.registryListeners);
        root.addProperty("listenersMapped", this.listeners.size());
        root.addProperty("resourcesRecorded", resourcesRecorded());
        root.addProperty("directoriesRecorded", directoriesRecorded());
        root.addProperty("readCalls", readCalls());
        root.addProperty("buildMs", this.buildMillis);
        root.addProperty("reloadMs", this.reloadMillis);
        root.addProperty("unattributedReads", this.unattributedReads);
        root.addProperty("edgesFromBytecode", this.edgesEstablishedFromBytecode);
        root.addProperty("edgeScanComplete", this.edgeScanComplete);
        root.addProperty("observed", "one full Minecraft.reloadResourcePacks() with delegating"
                + " listeners + a recording ResourceManager; reads belong to the listener whose"
                + " executors were running on that thread");

        JsonArray listenerArray = new JsonArray();
        for (Reads reads : this.listeners.values()) {
            JsonObject json = new JsonObject();
            json.addProperty("listener", reads.listener);
            json.addProperty("class", reads.className);
            json.addProperty("readCalls", reads.readCalls);
            json.addProperty("packLists", reads.packLists);
            json.add("resources", strings(reads.resources));
            json.add("directories", strings(reads.directories));
            json.add("namespaces", strings(reads.namespaces));
            listenerArray.add(json);
        }
        root.add("listeners", listenerArray);

        JsonArray edgeArray = new JsonArray();
        TreeSet<String> seen = new TreeSet<>();
        for (Map.Entry<String, SortedSet<String>> entry : this.edges.entrySet()) {
            for (String other : entry.getValue()) {
                String a = entry.getKey();
                String b = other;
                if (a.compareTo(b) > 0) {
                    String swap = a;
                    a = b;
                    b = swap;
                }
                if (seen.add(a + "\u0000" + b)) {
                    JsonObject json = new JsonObject();
                    json.addProperty("a", a);
                    json.addProperty("b", b);
                    edgeArray.add(json);
                }
            }
        }
        root.add("edges", edgeArray);

        JsonObject unattributed = new JsonObject();
        unattributed.add("resources", strings(this.unattributedResources));
        unattributed.add("directories", strings(this.unattributedDirectories));
        root.add("unattributed", unattributed);
        root.add("edgeScanNotes", strings(this.edgeScanNotes));
        return new GsonBuilder().setPrettyPrinting().create().toJson(root);
    }

    private static JsonArray strings(Iterable<String> values) {
        JsonArray array = new JsonArray();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    /**
     * Reads a map back. An unknown {@code format} is refused: a map written by a
     * different shape must not be used to decide what is safe to skip.
     */
    public static ResourceDependencyMap fromJson(String text) {
        JsonObject root = JsonParser.parseString(text).getAsJsonObject();
        int format = root.has("format") ? root.get("format").getAsInt() : -1;
        if (format != FORMAT) {
            throw new IllegalArgumentException("unsupported dependency-map format " + format
                    + " (this build writes " + FORMAT + ")");
        }
        ResourceDependencyMap map = new ResourceDependencyMap();
        map.gameVersion = string(root, "gameVersion");
        map.registryListeners = integer(root, "registryListeners");
        map.buildMillis = longValue(root, "buildMs");
        map.reloadMillis = longValue(root, "reloadMs");
        map.edgesEstablishedFromBytecode = integer(root, "edgesFromBytecode");
        map.edgeScanComplete = !root.has("edgeScanComplete") || root.get("edgeScanComplete").getAsBoolean();
        for (JsonElement element : array(root, "listeners")) {
            JsonObject json = element.getAsJsonObject();
            Reads reads = map.listener(string(json, "listener"), string(json, "class"));
            reads.readCalls = integer(json, "readCalls");
            reads.packLists = integer(json, "packLists");
            readStrings(json, "resources", reads.resources);
            readStrings(json, "directories", reads.directories);
            readStrings(json, "namespaces", reads.namespaces);
        }
        for (JsonElement element : array(root, "edges")) {
            JsonObject json = element.getAsJsonObject();
            map.edge(string(json, "a"), string(json, "b"));
        }
        if (root.has("unattributed")) {
            JsonObject unattributed = root.getAsJsonObject("unattributed");
            readStrings(unattributed, "resources", map.unattributedResources);
            readStrings(unattributed, "directories", map.unattributedDirectories);
        }
        if (root.has("edgeScanNotes")) {
            for (JsonElement element : array(root, "edgeScanNotes")) {
                map.edgeScanNotes.add(element.getAsString());
            }
        }
        map.unattributedReads = integer(root, "unattributedReads");
        return map;
    }

    private static void readStrings(JsonObject json, String name, SortedSet<String> into) {
        for (JsonElement element : array(json, name)) {
            into.add(element.getAsString());
        }
    }

    private static JsonArray array(JsonObject json, String name) {
        if (!json.has(name) || !json.get(name).isJsonArray()) {
            return new JsonArray();
        }
        return json.getAsJsonArray(name);
    }

    private static String string(JsonObject json, String name) {
        return json.has(name) && !json.get(name).isJsonNull() ? json.get(name).getAsString() : "";
    }

    private static int integer(JsonObject json, String name) {
        return json.has(name) && !json.get(name).isJsonNull() ? json.get(name).getAsInt() : 0;
    }

    private static long longValue(JsonObject json, String name) {
        return json.has(name) && !json.get(name).isJsonNull() ? json.get(name).getAsLong() : 0L;
    }

    /** For the UI: the listeners in registration order, with their read counts. */
    public synchronized List<String> summaryLines() {
        List<String> lines = new ArrayList<>();
        for (Reads reads : this.listeners.values()) {
            lines.add(reads.listener + "  resources=" + reads.resources.size()
                    + " directories=" + reads.directories.size()
                    + " reads=" + reads.readCalls);
        }
        return lines;
    }
}
