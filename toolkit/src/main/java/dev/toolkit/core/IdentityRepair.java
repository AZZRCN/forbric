package dev.toolkit.core;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Repairs the identity structures a UUID write leaves stale.
 *
 * <h2>Why this class exists</h2>
 *
 * <p>A {@code UUID} is not just a field. In this build an entity is also held by
 * a {@code Map<UUID, Entity>} (the level's entity lookup), by a
 * {@code Set<UUID>} of known ids, and by a cached {@code String} form of its own
 * id. Writing the field alone leaves the entity resolvable by the old id and
 * invisible by the new one, and the game's own duplicate check still believes
 * the old id belongs to something.
 *
 * <h2>What it does not do</h2>
 *
 * <p>It does not contain a list of game classes or field names. It scans, by
 * reflection, from caller-supplied live roots (in the game: the server level and
 * the client level) for:
 *
 * <ul>
 *   <li>UUID-typed fields on the edited object(s) whose value is the old id
 *       (including the entity's own cached String form of it);</li>
 *   <li>{@code Map}s that map the old id to one of the edited objects themselves
 *       (identity, not equality) - that is an index entry for this object, so it
 *       is re-keyed;</li>
 *   <li>UUID {@code Collection}s on the identity domain of those maps: an object
 *       that also directly references the map's owner (e.g. a manager holding
 *       both the lookup and a set of known ids), so the set is re-membered. A
 *       UUID set elsewhere is <b>left untouched</b> and reported.</li>
 * </ul>
 *
 * <p>Every repair is described with the concrete class/field it touched, so the
 * evidence can be checked rather than believed. Because the scan is bounded
 * (depth, object budget), {@link Plan#complete()} is false when the budget was
 * exhausted, and callers must refuse the write instead of performing a partial
 * repair. The game-side caller additionally verifies the observable lookups
 * after applying the plan; a scan that missed an index deeper than the depth
 * limit therefore fails loudly instead of claiming success.
 */
public final class IdentityRepair {

    /** Bounds for one scan. Depth 2 reaches level -&gt; manager -&gt; lookup -&gt; map in this build. */
    public record Limits(int maxDepth, int maxNodes) {
        public static Limits defaults() {
            return new Limits(2, 8000);
        }

        public Limits checked() {
            return new Limits(Math.max(0, this.maxDepth), Math.max(1, this.maxNodes));
        }
    }

    public enum ActionKind {
        SUBJECT_FIELD,
        MAP_ENTRY,
        UUID_COLLECTION
    }

    /** One planned repair. Everything is a live reference; nothing is re-resolved later. */
    public static final class Action {
        private final ActionKind kind;
        private final Object owner;
        private final Field field;
        private final Map<Object, Object> map;
        private final Collection<Object> collection;
        private final UUID oldId;
        private final UUID newId;
        private final String description;

        private Action(ActionKind kind, Object owner, Field field, Map<Object, Object> map,
                Collection<Object> collection, UUID oldId, UUID newId, String description) {
            this.kind = kind;
            this.owner = owner;
            this.field = field;
            this.map = map;
            this.collection = collection;
            this.oldId = oldId;
            this.newId = newId;
            this.description = description;
        }

        public ActionKind kind() {
            return this.kind;
        }

        public String description() {
            return this.description;
        }

        Object owner() {
            return this.owner;
        }

        Collection<Object> collection() {
            return this.collection;
        }
    }

    public record ApplyResult(boolean ok, List<String> applied, List<String> failures) {}

    /** The result of scanning: repairs to run, structures skipped, and whether the scan finished. */
    public static final class Plan {
        private final List<Action> actions;
        private final List<String> skipped;
        private final boolean complete;
        private final int scanned;
        private final int depthLimited;
        private final long millis;
        private final String oldText;
        private final String newText;

        private Plan(List<Action> actions, List<String> skipped, boolean complete, int scanned,
                int depthLimited, long millis, String oldText, String newText) {
            this.actions = actions;
            this.skipped = skipped;
            this.complete = complete;
            this.scanned = scanned;
            this.depthLimited = depthLimited;
            this.millis = millis;
            this.oldText = oldText;
            this.newText = newText;
        }

        public boolean complete() {
            return this.complete;
        }

        public int actionCount() {
            return this.actions.size();
        }

        public int scanned() {
            return this.scanned;
        }

        public int depthLimited() {
            return this.depthLimited;
        }

        public long millis() {
            return this.millis;
        }

        public List<String> skipped() {
            return List.copyOf(this.skipped);
        }

        public List<String> descriptions() {
            List<String> out = new ArrayList<>();
            for (Action action : this.actions) {
                out.add(action.description());
            }
            return out;
        }

        public String summary() {
            return "scanned=" + this.scanned
                    + " depthLimited=" + this.depthLimited
                    + " actions=" + this.actions.size()
                    + " skipped=" + this.skipped.size()
                    + " complete=" + this.complete
                    + " ms=" + this.millis;
        }

        public ApplyResult apply() {
            List<String> applied = new ArrayList<>();
            List<String> failures = new ArrayList<>();
            for (Action action : this.actions) {
                try {
                    switch (action.kind) {
                        case SUBJECT_FIELD -> {
                            Object value = action.field.getType() == UUID.class
                                    ? action.newId
                                    : action.newId.toString();
                            ReflectAccess.WriteResult result = ReflectAccess.write(
                                    action.owner, action.field, value);
                            applied.add(action.description + " mechanism=" + result.mechanism()
                                    + " now=" + Values.render(result.after(), 80));
                        }
                        case MAP_ENTRY -> {
                            Object value = action.map.get(action.oldId);
                            action.map.remove(action.oldId);
                            action.map.put(action.newId, value);
                            applied.add(action.description + " now=" + Values.render(
                                    action.map.get(action.newId), 80));
                        }
                        case UUID_COLLECTION -> {
                            boolean removed = action.collection.remove(action.oldId);
                            boolean added = action.collection.add(action.newId);
                            if (!added) {
                                failures.add(action.description + " could not add the new id"
                                        + " (remove=" + removed + ")");
                            } else {
                                applied.add(action.description + " removedOld=" + removed);
                            }
                        }
                    }
                } catch (Throwable failure) {
                    failures.add(action.description + " failed: " + failure);
                }
            }
            return new ApplyResult(failures.isEmpty(), applied, failures);
        }
    }

    private IdentityRepair() {}

    public static Plan plan(List<Object> subjects, UUID oldId, UUID newId, List<Object> roots,
            Limits requestedLimits) {
        long started = System.nanoTime();
        Limits limits = (requestedLimits == null ? Limits.defaults() : requestedLimits).checked();
        Set<Object> subjectSet = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object subject : subjects) {
            if (subject != null) {
                subjectSet.add(subject);
            }
        }
        if (subjectSet.isEmpty()) {
            throw new IllegalArgumentException("identity repair needs at least one subject object");
        }
        if (oldId == null || newId == null) {
            throw new IllegalArgumentException("identity repair needs both the old and the new id");
        }
        if (oldId.equals(newId)) {
            throw new IllegalArgumentException("old and new id are the same");
        }

        List<Action> actions = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Set<Object> seenMaps = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> seenCollections = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

        // Pass 1: the edited objects' own UUID fields and cached string forms.
        for (Object subject : subjectSet) {
            Class<?> type = subject.getClass();
            for (Class<?> cursor = type; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
                for (Field field : cursor.getDeclaredFields()) {
                    if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Object value;
                    try {
                        value = ReflectAccess.read(subject, field);
                    } catch (Throwable unreadable) {
                        continue;
                    }
                    boolean isUuidField = field.getType() == UUID.class && oldId.equals(value);
                    boolean isCachedText = field.getType() == String.class
                            && oldId.toString().equals(value);
                    if (!isUuidField && !isCachedText) {
                        continue;
                    }
                    String description = "field " + type.getName() + "#" + field.getName()
                            + (isCachedText ? " (cached string form)" : "");
                    actions.add(new Action(ActionKind.SUBJECT_FIELD, subject, field, null, null,
                            oldId, newId, description));
                }
            }
        }

        // Pass 2: bounded reflection scan from the caller's live roots.
        Set<Object> visited = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Map<Object, Set<Object>> references = new IdentityHashMap<>();
        List<Collection<Object>> collectionCandidates = new ArrayList<>();
        Map<Object, Object> collectionOwners = new IdentityHashMap<>();
        Map<Object, String> collectionDescriptions = new IdentityHashMap<>();
        ArrayDeque<Object[]> queue = new ArrayDeque<>();
        for (Object root : roots) {
            if (root != null) {
                queue.add(new Object[]{root, 0});
            }
        }
        int scanned = 0;
        int depthLimited = 0;
        boolean budgetExhausted = false;
        while (!queue.isEmpty()) {
            Object[] item = queue.poll();
            Object current = item[0];
            int depth = (Integer) item[1];
            if (current == null || !visited.add(current)) {
                continue;
            }
            if (scanned >= limits.maxNodes()) {
                budgetExhausted = true;
                break;
            }
            scanned++;
            Class<?> type = current.getClass();
            Set<Object> refs = references.computeIfAbsent(current,
                    ignored -> java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
            for (Class<?> cursor = type; cursor != null && cursor != Object.class; cursor = cursor.getSuperclass()) {
                for (Field field : cursor.getDeclaredFields()) {
                    if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Object value;
                    try {
                        value = ReflectAccess.read(current, field);
                    } catch (Throwable unreadable) {
                        continue;
                    }
                    if (value == null) {
                        continue;
                    }
                    String ownerText = type.getName() + "#" + field.getName();
                    if (value instanceof Map<?, ?> rawMap) {
                        @SuppressWarnings("unchecked")
                        Map<Object, Object> map = (Map<Object, Object>) rawMap;
                        if (safeContainsKey(map, oldId)) {
                            Object mapped;
                            try {
                                mapped = map.get(oldId);
                            } catch (Throwable incompatibleKey) {
                                continue;
                            }
                            if (subjectSet.contains(mapped)) {
                                if (seenMaps.add(map)) {
                                    String description = "map " + ownerText + " : "
                                            + map.getClass().getName();
                                    actions.add(new Action(ActionKind.MAP_ENTRY, current, field, map,
                                            null, oldId, newId, description));
                                }
                            } else {
                                skipped.add("map " + ownerText + " holds the old id but maps it to "
                                        + (mapped == null ? "null" : mapped.getClass().getName())
                                        + " (not the edited object); left untouched");
                            }
                        }
                        continue;
                    }
                    if (value instanceof Collection<?> rawCollection && !(value instanceof Map)) {
                        @SuppressWarnings("unchecked")
                        Collection<Object> collection = (Collection<Object>) rawCollection;
                        if (containsUuid(collection, oldId) && seenCollections.add(collection)) {
                            collectionCandidates.add(collection);
                            collectionOwners.put(collection, current);
                            collectionDescriptions.put(collection, ownerText + " : "
                                    + collection.getClass().getName());
                        }
                        continue;
                    }
                    if (GraphWalker.isOpaque(value.getClass()) || value.getClass().isArray()) {
                        continue;
                    }
                    refs.add(value);
                    if (depth < limits.maxDepth()) {
                        queue.add(new Object[]{value, depth + 1});
                    } else {
                        depthLimited++;
                    }
                }
            }
        }

        // Pass 3: only collections that live in the same identity domain as a
        // repaired map are re-membered. Anything else is reported, not guessed.
        Set<Object> mapOwners = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (Action action : actions) {
            if (action.kind == ActionKind.MAP_ENTRY) {
                mapOwners.add(action.owner());
            }
        }
        for (Collection<Object> collection : collectionCandidates) {
            Object owner = collectionOwners.get(collection);
            boolean inDomain = owner != null && mapOwners.contains(owner);
            if (!inDomain && owner != null) {
                Set<Object> ownerRefs = references.get(owner);
                if (ownerRefs != null) {
                    for (Object mapOwner : mapOwners) {
                        if (ownerRefs.contains(mapOwner)) {
                            inDomain = true;
                            break;
                        }
                    }
                }
            }
            if (inDomain) {
                actions.add(new Action(ActionKind.UUID_COLLECTION, null, null, null, collection,
                        oldId, newId, "collection " + collectionDescriptions.get(collection)));
            } else {
                skipped.add("collection " + collectionDescriptions.get(collection)
                        + " holds the old id but is outside the repaired identity domain;"
                        + " left untouched");
            }
        }

        long millis = (System.nanoTime() - started) / 1_000_000L;
        return new Plan(actions, skipped, !budgetExhausted, scanned, depthLimited, millis,
                oldId.toString(), newId.toString());
    }

    private static boolean containsUuid(Collection<Object> collection, UUID oldId) {
        try {
            for (Object element : collection) {
                if (oldId.equals(element)) {
                    return true;
                }
            }
        } catch (Throwable concurrentModification) {
            return false;
        }
        return false;
    }

    /**
     * Sorted maps with a natural comparator throw when asked about a key of a
     * different type; a scan over arbitrary game maps must treat that as "not
     * this map" rather than dying.
     */
    private static boolean safeContainsKey(Map<Object, Object> map, Object key) {
        try {
            return map.containsKey(key);
        } catch (Throwable incompatibleKey) {
            return false;
        }
    }
}
