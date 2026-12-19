package dev.toolkit.client;

import dev.toolkit.core.IdentityRepair;
import dev.toolkit.core.ReflectAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Entity identity: the stable patch identity, and the UUID write that keeps the
 * world's indexes consistent.
 *
 * <h2>Patch identity: a scoreboard tag, not a UUID</h2>
 *
 * <p>A UUID is the thing this editor can change, so it cannot also be the
 * identity a patch uses to find its target after a save reload. An entity's
 * network id is session-local. What survives both a save reload and a UUID edit
 * is the entity's own scoreboard tag (persisted as {@code Tags} in the entity
 * NBT). {@link #patchRootId} therefore assigns a {@code toolkit-xxxxxxxx} tag
 * when one is missing and records {@code tag:<tag>} as the patch root id.
 * Resolution requires exactly one loaded entity carrying the tag; two matches
 * are refused as ambiguous rather than guessed.
 *
 * <h2>The UUID write</h2>
 *
 * <p>The write itself is planned by {@link IdentityRepair} (generic reflection)
 * and then verified through the game's own lookups:
 * {@code level.getEntity(newId) == entity}, {@code level.getEntity(oldId) ==
 * null}, the private known-id set, and the client-side mirror when it is already
 * loaded. A plan that ran out of scan budget is refused <b>before</b> the field
 * is written, so a partial repair cannot be reported as a success.
 *
 * <h2>Refusal: players</h2>
 *
 * <p>Editing a <b>player's</b> UUID is refused with a named reason, not silently
 * half-done: the identity is also bound to the {@code GameProfile}, to
 * {@code PlayerList.playersByUUID}, to the per-UUID stats and advancement maps,
 * and to on-disk {@code <uuid>.json} files, plus server-side player-info
 * packets. Repairing all of that safely is not implemented, so the editor says
 * so and leaves the field alone.
 *
 * <h2>Unsafe limits</h2>
 *
 * <p>{@code Entity.uuid} is not final in this build, so the write normally uses
 * a {@code VarHandle}. The repair then re-keys collections directly; that
 * bypasses whatever invariants the game keeps around them (e.g. the duplicate
 * warning in the entity lookup). This is a debug editor on a copy world.
 */
public final class EntityIdentity {

    public static final String TAG_PREFIX = "toolkit-";

    public record Outcome(boolean ok, String message, String mechanism, String planSummary) {
        public static Outcome fail(String message) {
            return new Outcome(false, message, "none", "");
        }
    }

    /** Exactly one loaded entity carries the tag, or the reason it could not be resolved. */
    public record TagLookup(Entity entity, ServerLevel level, int matches, String reason) {
        public boolean ok() {
            return this.entity != null && this.matches == 1;
        }
    }

    private EntityIdentity() {}

    // --------------------------------------------------------------- identity

    public static String ensureTag(Minecraft mc, Entity entity) {
        return onServer(mc, () -> ensureTagOnThread(entity));
    }

    private static String ensureTagOnThread(Entity entity) {
        for (String tag : entity.entityTags()) {
            if (tag.startsWith(TAG_PREFIX)) {
                return tag;
            }
        }
        String tag = TAG_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        entity.addTag(tag);
        return tag;
    }

    /** {@code tag:<tag>} for the patch file; assigns the tag if the entity has none. */
    public static String patchRootId(Minecraft mc, Entity entity) {
        return "tag:" + ensureTag(mc, entity);
    }

    public static TagLookup resolveTag(IntegratedServer server, String tag) {
        Entity found = null;
        ServerLevel foundLevel = null;
        int matches = 0;
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity entity : level.getEntities().getAll()) {
                if (entity.entityTags().contains(tag)) {
                    matches++;
                    if (found == null) {
                        found = entity;
                        foundLevel = level;
                    }
                }
            }
        }
        String reason;
        if (matches == 0) {
            reason = "no loaded entity carries the tag '" + tag + "'";
        } else if (matches > 1) {
            reason = matches + " loaded entities carry the tag '" + tag + "'; refusing an ambiguous target";
        } else {
            reason = "resolved " + found.getType() + " " + found.getUUID() + " in "
                    + foundLevel.dimension().identifier();
        }
        return new TagLookup(found, foundLevel, matches, reason);
    }

    // ------------------------------------------------------------------ write

    /**
     * Rewrites one entity UUID field and repairs the identity structures.
     * Must end up on the integrated server's thread; called from the client
     * thread it is marshalled there and waited for (bounded).
     */
    public static Outcome rewriteUuid(Object subject, Field field, UUID newId, Minecraft mc) {
        if (!(subject instanceof Entity)) {
            return Outcome.fail(I18n.s("toolkit.identity.not.entity",
                    subject == null ? "null" : subject.getClass().getName()));
        }
        if (subject instanceof Player) {
            return Outcome.fail(I18n.s("toolkit.identity.player.refused"));
        }
        try {
            return onServer(mc, () -> rewriteOnThread((Entity) subject, field, newId, mc));
        } catch (RuntimeException failure) {
            return Outcome.fail(I18n.s("toolkit.identity.thread.failed", failure.getMessage()));
        }
    }

    private static Outcome rewriteOnThread(Entity entity, Field field, UUID newId, Minecraft mc) {
        if (field == null) {
            return Outcome.fail(I18n.s("toolkit.identity.no.uuid"));
        }
        Object before;
        try {
            before = ReflectAccess.read(entity, field);
        } catch (Throwable failure) {
            return Outcome.fail(I18n.s("toolkit.identity.read.failed", String.valueOf(failure)));
        }
        if (!(before instanceof UUID oldId)) {
            return Outcome.fail(I18n.s("toolkit.identity.not.uuid", field.getName()));
        }
        if (oldId.equals(newId)) {
            return Outcome.fail(I18n.s("toolkit.identity.same"));
        }

        Level level = entity.level();
        ServerLevel serverLevel = level instanceof ServerLevel server ? server : null;
        Level clientLevel = mc.level;
        Entity clientMirror = clientLevel == null ? null : clientLevel.getEntity(oldId);

        List<Object> subjects = new ArrayList<>();
        subjects.add(entity);
        if (clientMirror != null && clientMirror != entity) {
            subjects.add(clientMirror);
        }
        List<Object> roots = new ArrayList<>();
        if (serverLevel != null) {
            roots.add(serverLevel);
        }
        if (clientLevel != null) {
            roots.add(clientLevel);
        }
        if (roots.isEmpty()) {
            return Outcome.fail(I18n.s("toolkit.identity.no.level"));
        }

        IdentityRepair.Plan plan;
        try {
            plan = IdentityRepair.plan(subjects, oldId, newId, roots, IdentityRepair.Limits.defaults());
        } catch (RuntimeException failure) {
            return Outcome.fail(I18n.s("toolkit.identity.plan.failed", failure.getMessage()));
        }
        log("PLAN field=" + field.getName() + " old=" + oldId + " new=" + newId
                + " mirror=" + (clientMirror == null ? "not-loaded" : clientMirror.getClass().getName())
                + " " + plan.summary());
        for (String description : plan.descriptions()) {
            log("  action " + description);
        }
        for (String skipped : plan.skipped()) {
            log("  skipped " + skipped);
        }
        if (!plan.complete()) {
            return Outcome.fail(I18n.s("toolkit.identity.budget", plan.summary()));
        }

        IdentityRepair.ApplyResult applied = plan.apply();
        for (String line : applied.applied()) {
            log("  applied " + line);
        }
        if (!applied.ok()) {
            return Outcome.fail(I18n.s("toolkit.identity.failed",
                    String.join("; ", applied.failures())));
        }

        // The client mirror can arrive from its spawn packet between planning and
        // now (the server and client are separate threads). Catch that case with a
        // second, mirror-only plan instead of leaving the client index stale.
        int extraRepairs = 0;
        if (clientLevel != null) {
            Entity lateMirror = clientLevel.getEntity(oldId);
            if (lateMirror != null && !subjects.contains(lateMirror)) {
                IdentityRepair.Plan mirrorPlan;
                try {
                    mirrorPlan = IdentityRepair.plan(List.of(lateMirror), oldId, newId,
                            List.of(clientLevel), IdentityRepair.Limits.defaults());
                } catch (RuntimeException failure) {
                    return Outcome.fail(I18n.s("toolkit.identity.mirror.plan.failed",
                            failure.getMessage()));
                }
                log("  late client mirror appeared; " + mirrorPlan.summary());
                if (!mirrorPlan.complete()) {
                    return Outcome.fail(I18n.s("toolkit.identity.mirror.budget",
                            mirrorPlan.summary()));
                }
                IdentityRepair.ApplyResult mirrorApplied = mirrorPlan.apply();
                for (String line : mirrorApplied.applied()) {
                    log("  mirror applied " + line);
                }
                if (!mirrorApplied.ok()) {
                    return Outcome.fail(I18n.s("toolkit.identity.mirror.failed",
                            String.join("; ", mirrorApplied.failures())));
                }
                extraRepairs = mirrorApplied.applied().size();
            }
        }

        String mechanism = mechanismOf(applied);
        List<String> problems = verify(entity, oldId, newId, serverLevel, clientLevel);
        if (!problems.isEmpty()) {
            return new Outcome(false, I18n.s("toolkit.identity.verify.failed",
                    String.join("; ", problems)), mechanism, plan.summary());
        }
        String message = I18n.s("toolkit.identity.ok", oldId, newId, subjects.size() - 1,
                applied.applied().size(), extraRepairs > 0
                        ? I18n.s("toolkit.identity.late.repairs", extraRepairs) : "");
        return new Outcome(true, message, mechanism, plan.summary());
    }

    /** Checks the observable lookups plus the private loaded-id index, duck-typed. */
    private static List<String> verify(Entity entity, UUID oldId, UUID newId,
            ServerLevel serverLevel, Level clientLevel) {
        List<String> problems = new ArrayList<>();
        if (serverLevel != null) {
            if (serverLevel.getEntity(newId) != entity) {
                problems.add("server level lookup by the new id does not return the entity");
            }
            if (serverLevel.getEntity(oldId) != null) {
                problems.add("server level lookup by the old id still resolves");
            }
            for (String index : loadedIndexes(serverLevel, newId)) {
                log("  index new-id " + index);
            }
            for (String index : loadedIndexes(serverLevel, oldId)) {
                log("  index old-id " + index);
            }
            if (!loadedIndex(serverLevel, newId, true)) {
                problems.add("the server's loaded-id set does not contain the new id");
            }
            if (loadedIndex(serverLevel, oldId, true)) {
                problems.add("the server's loaded-id set still contains the old id");
            }
        }
        if (clientLevel != null) {
            Entity mirror = clientLevel.getEntity(newId);
            Entity stale = clientLevel.getEntity(oldId);
            if (oldId.equals(newId)) {
                problems.add("client check cannot distinguish identical ids");
            } else if (stale != null) {
                problems.add("client level lookup by the old id still resolves");
            } else if (mirror != null) {
                log("  client mirror new-id=" + mirror.getClass().getName()
                        + " uuid=" + mirror.getUUID());
            } else {
                log("  client mirror not loaded under either id yet (spawn packet may still be"
                        + " in flight); the proof re-checks after ticking");
            }
        }
        return problems;
    }

    private static String mechanismOf(IdentityRepair.ApplyResult applied) {
        for (String line : applied.applied()) {
            int index = line.indexOf("mechanism=");
            if (index >= 0) {
                int end = line.indexOf(' ', index);
                return line.substring(index + "mechanism=".length(),
                        end < 0 ? line.length() : end);
            }
        }
        return "plan";
    }

    /** Calls a public {@code isLoaded(UUID)} on any direct field of {@code root}, if present. */
    private static boolean loadedIndex(Object root, UUID id, boolean requireUnanimous) {
        List<Boolean> values = new ArrayList<>();
        for (Class<?> cursor = root.getClass(); cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Field field : cursor.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Object value;
                try {
                    value = ReflectAccess.read(root, field);
                } catch (Throwable unreadable) {
                    continue;
                }
                if (value == null) {
                    continue;
                }
                Method method = findIsLoaded(value.getClass());
                if (method == null) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    Object result = method.invoke(value, id);
                    if (result instanceof Boolean loaded) {
                        values.add(loaded);
                    }
                } catch (Throwable ignored) {
                    // A field that has the shape but not the meaning is not an index.
                }
            }
        }
        if (values.isEmpty()) {
            return !requireUnanimous;
        }
        return values.stream().allMatch(Boolean::booleanValue);
    }

    private static List<String> loadedIndexes(Object root, UUID id) {
        List<String> out = new ArrayList<>();
        for (Class<?> cursor = root.getClass(); cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Field field : cursor.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Object value;
                try {
                    value = ReflectAccess.read(root, field);
                } catch (Throwable unreadable) {
                    continue;
                }
                if (value == null) {
                    continue;
                }
                Method method = findIsLoaded(value.getClass());
                if (method == null) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    out.add(value.getClass().getName() + "@" + field.getName()
                            + " isLoaded(" + id + ")=" + method.invoke(value, id));
                } catch (Throwable ignored) {
                    // not an index
                }
            }
        }
        return out;
    }

    private static Method findIsLoaded(Class<?> type) {
        try {
            return type.getMethod("isLoaded", UUID.class);
        } catch (NoSuchMethodException missing) {
            return null;
        }
    }

    // -------------------------------------------------------------- threading

    private static <T> T onServer(Minecraft mc, java.util.function.Supplier<T> action) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return action.get();
        }
        if (Thread.currentThread() == server.getRunningThread()) {
            return action.get();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        server.execute(() -> {
            try {
                future.complete(action.get());
            } catch (Throwable failure) {
                future.completeExceptionally(failure);
            }
        });
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("the integrated server thread did not complete the"
                    + " identity operation within 10s: " + failure, failure);
        }
    }

    private static void log(String message) {
        System.out.println("[ToolkitIdentity] " + message);
    }
}
