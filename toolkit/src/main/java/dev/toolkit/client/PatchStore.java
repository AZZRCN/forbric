package dev.toolkit.client;

import dev.toolkit.core.PatchFile;
import dev.toolkit.core.PatchIdentity;
import dev.toolkit.core.PatchRecord;
import dev.toolkit.core.Patcher;
import dev.toolkit.core.ReflectAccess;
import dev.toolkit.core.Segment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Patch set storage, export, re-apply, and the world-join auto-apply hook —
 * including the <b>write-through</b> step that puts every applied edit into the
 * game's own save path.
 *
 * <h2>Resolution is save-side</h2>
 *
 * <p>Every root resolves to the object the game serialises: the
 * integrated-server {@code ServerPlayer}, the {@code ServerLevel}, the server
 * entity, the server block entity. Resolving {@code mc.player}/{@code mc.level}
 * would edit a client mirror that is never written. {@link PatchIdentity}
 * documents the identity forms.
 *
 * <p>Entity patches are queued and retried for a bounded number of ticks because
 * at world join the entity's chunk may not be loaded yet; the queue drains on the
 * server thread. A record that never resolves is reported as a failed patch with
 * its reason, not dropped.
 *
 * <h2>Write-through</h2>
 *
 * <p>After the value write and the {@code afterApply} hooks, {@link Persistence}
 * marks the save container dirty (block-entity {@code setChanged}, player file,
 * {@code SavedData#setDirty}, entity chunk) and {@link SavedForm} is used to
 * check that the value really is in the object's serialised form. The result is
 * logged as a {@code [ToolkitPersist]} line and stored on the patch record, so
 * the UI can call a runtime-only edit runtime-only.
 */
public final class PatchStore {

    public static final List<PatchRecord> RECORDS = new ArrayList<>();

    private static final int ENTITY_TIMEOUT_TICKS = 400;
    private static final int ENTITY_RETRY_EVERY_TICKS = 5;

    private static boolean autoApplied;
    private static final List<EntityTask> ENTITY_TASKS = new ArrayList<>();
    private static boolean entityTaskInFlight;
    private static int entityTicks;
    private static int entitySubmissions;
    private static int entityApplied;
    private static int entityFailed;
    private static boolean entitySummaryLogged;

    private static final class EntityTask {
        private final PatchRecord record;
        private volatile boolean done;
        private volatile String verdict;

        private EntityTask(PatchRecord record) {
            this.record = record;
        }
    }

    private PatchStore() {}

    public static Path file(Minecraft mc) {
        String override = System.getProperty("toolkit.patches.file", "");
        if (!override.isBlank()) {
            return Path.of(override);
        }
        return mc.gameDirectory.toPath().resolve("toolkit").resolve("patches.json");
    }

    public static void add(PatchRecord record) {
        RECORDS.add(record);
    }

    public static String export(Minecraft mc) {
        try {
            Path path = file(mc);
            PatchFile.of(RECORDS).write(path);
            System.out.println("[ToolkitPatch] exported count=" + RECORDS.size() + " file=" + path.toAbsolutePath());
            return I18n.s("toolkit.patches.exported", RECORDS.size(), path.toAbsolutePath());
        } catch (IOException failure) {
            System.out.println("[ToolkitPatch] export FAILED " + failure);
            return I18n.s("toolkit.patches.export.failed", failure.getMessage());
        }
    }

    public static String applyFile(Minecraft mc) {
        Path path = file(mc);
        if (!Files.exists(path)) {
            return I18n.s("toolkit.patches.no.file", path.toAbsolutePath());
        }
        try {
            PatchFile patchFile = PatchFile.read(path);
            return applyAll(mc, patchFile);
        } catch (IOException failure) {
            return I18n.s("toolkit.patches.read.failed", failure.getMessage());
        }
    }

    public static String applyAll(Minecraft mc, PatchFile patchFile) {
        int applied = 0;
        int failed = 0;
        int queued = 0;
        synchronized (ENTITY_TASKS) {
            ENTITY_TASKS.clear();
            entitySummaryLogged = false;
            entityApplied = 0;
            entityFailed = 0;
            entitySubmissions = 0;
            entityTicks = 0;
        }
        for (PatchRecord record : patchFile.patches) {
            if ("entity".equals(record.rootKind)) {
                synchronized (ENTITY_TASKS) {
                    ENTITY_TASKS.add(new EntityTask(record));
                }
                queued++;
                System.out.println("[ToolkitPatch] queued entity id=" + record.rootId
                        + " path=" + record.displayPath + " reason=needs the entity loaded + server thread");
                continue;
            }
            Object root;
            try {
                root = resolve(mc, record);
            } catch (RuntimeException failure) {
                failed++;
                System.out.println("[ToolkitPatch] FAILED kind=" + record.rootKind
                        + " id=" + record.rootId + " reason=resolve threw " + failure);
                continue;
            }
            if (root == null) {
                failed++;
                System.out.println("[ToolkitPatch] skip kind=" + record.rootKind
                        + " id=" + record.rootId + " reason=no live save-side root");
                continue;
            }
            SavedForm.Snapshot before = SavedForm.capture(root);
            Patcher.ApplyResult result = Patcher.apply(root, record, hookContext(mc));
            if (result.ok()) {
                applied++;
                String persist = persistAfterEdit(root, record, before);
                System.out.println("[ToolkitPatch] applied kind=" + record.rootKind
                        + " id=" + record.rootId + " path=" + record.displayPath
                        + " value=" + record.value + " mechanism=" + result.mechanism()
                        + " detail=" + result.message() + " persist={" + persist + "}");
            } else {
                failed++;
                System.out.println("[ToolkitPatch] FAILED kind=" + record.rootKind
                        + " id=" + record.rootId + " path=" + record.displayPath
                        + " reason=" + result.message());
            }
        }
        System.out.println("[ToolkitPatch] apply-summary applied=" + applied + " failed=" + failed
                + " queuedEntity=" + queued + " total=" + patchFile.patches.size());
        return I18n.s("toolkit.patches.applied", applied, failed, queued);
    }

    /**
     * Write-through for one applied/recorded edit. Captures the saved form,
     * marks the save container dirty, and stores the outcome on the record.
     *
     * @return the log line (also printed here exactly once)
     */
    public static String persistAfterEdit(Object root, PatchRecord record, SavedForm.Snapshot before) {
        Persistence.WriteThrough writeThrough = Persistence.afterWrite(root, before,
                Minecraft.getInstance());
        // A ServerLevel owns level.dat AND points at several runtime mirrors (the
        // weather object is one). A write into such a mirror marks the level dirty
        // but never changes what the game serialises; captions that as "persisted"
        // would be a false claim, so the edited leaf must appear in the diff.
        if (writeThrough.persisted() && root instanceof ServerLevel
                && !editedLeafChanged(record, writeThrough.savedFormPaths())) {
            writeThrough = new Persistence.WriteThrough(false, writeThrough.route(),
                    writeThrough.savedFormKind(), writeThrough.savedFormPaths(),
                    writeThrough.detail(),
                    I18n.s("toolkit.persist.leaf.unchanged"));
        }
        record.setPersistence(writeThrough.persisted(), writeThrough.route(),
                writeThrough.savedFormKind(), writeThrough.savedFormPaths());
        String line = I18n.s("toolkit.persist.line", record.rootKind, record.rootId,
                record.displayPath, writeThrough.line());
        System.out.println("[ToolkitPersist] " + line);
        if (!writeThrough.persisted()) {
            System.out.println("[ToolkitPersist] LABEL runtime-only: " + record.displayPath
                    + " reason=" + writeThrough.refusal());
        }
        return writeThrough.line();
    }

    private static boolean editedLeafChanged(PatchRecord record, List<String> changedPaths) {
        if (record.path == null || record.path.isEmpty() || changedPaths == null
                || changedPaths.isEmpty()) {
            return false;
        }
        Segment last = record.path.get(record.path.size() - 1);
        String leaf = switch (last.kind) {
            case Segment.FIELD -> last.field;
            case Segment.MAP_KEY -> last.mapKey;
            default -> null;
        };
        if (leaf == null || leaf.isBlank()) {
            // Index writes have no name of their own; the parent field is the
            // identity (for items[0].count the parent path ends in "count").
            return !changedPaths.isEmpty();
        }
        for (String path : changedPaths) {
            if (path.equals(leaf) || path.endsWith("." + leaf)) {
                return true;
            }
        }
        return false;
    }

    private static List<Object> hookContext(Minecraft mc) {
        List<Object> context = new ArrayList<>();
        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null) {
            context.addAll(server.getPlayerList().getPlayers());
        }
        if (mc.player != null) {
            context.add(mc.player);
        }
        return context;
    }

    static Object resolve(Minecraft mc, PatchRecord record) {
        if (record.rootKind == null) {
            return null;
        }
        PatchIdentity.Parsed identity;
        try {
            identity = PatchIdentity.parse(record.rootKind, record.rootId);
        } catch (IllegalArgumentException bad) {
            System.out.println("[ToolkitPatch] FAILED kind=" + record.rootKind + " id=" + record.rootId
                    + " reason=" + bad.getMessage());
            return null;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        return switch (identity.rootKind()) {
            case PatchIdentity.KIND_PLAYER -> resolvePlayer(mc, identity);
            case PatchIdentity.KIND_LEVEL -> resolveLevel(mc, identity);
            case PatchIdentity.KIND_BLOCK_STATE -> {
                Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(identity.uuid()));
                yield block == null ? null : block.defaultBlockState();
            }
            case PatchIdentity.KIND_BLOCK_ENTITY -> resolveBlockEntity(server, identity);
            case PatchIdentity.KIND_ENTITY -> resolveEntity(mc, identity);
            default -> null;
        };
    }

    private static ServerLevel serverLevel(Minecraft mc, String dimension) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return null;
        }
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimension)));
    }

    private static Object resolvePlayer(Minecraft mc, PatchIdentity.Parsed identity) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            // Remote server: only a client mirror exists, and it is refused rather
            // than edited as if it were the saved player.
            System.out.println("[ToolkitPatch] player id=" + identity.render()
                    + " reason=no integrated server; a remote server's player data is not editable");
            return null;
        }
        if (identity.uuid() != null) {
            return server.getPlayerList().getPlayer(UUID.fromString(identity.uuid()));
        }
        return server.getPlayerList().getPlayerByName(identity.player());
    }

    private static Object resolveLevel(Minecraft mc, PatchIdentity.Parsed identity) {
        ServerLevel level = serverLevel(mc, identity.dimension());
        if (level != null) {
            return level;
        }
        if (mc.level != null && mc.level.dimension().identifier().toString().equals(identity.dimension())) {
            System.out.println("[ToolkitPatch] level id=" + identity.render()
                    + " reason=no integrated server; editing the ClientLevel is refused for persistence"
                    + " (it is a render mirror, not the saved level)");
        }
        return null;
    }

    private static Object resolveEntity(Minecraft mc, PatchIdentity.Parsed identity) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return resolveClientEntity(mc, identity);
        }
        if (identity.form().equals("entity-tag")) {
            EntityIdentity.TagLookup lookup = EntityIdentity.resolveTag(server, identity.tag());
            if (!lookup.ok()) {
                System.out.println("[ToolkitPatch] entity resolve id=" + identity.render()
                        + " reason=" + lookup.reason());
                return null;
            }
            return lookup.entity();
        }
        UUID uuid = UUID.fromString(identity.uuid());
        for (ServerLevel level : server.getAllLevels()) {
            Entity found = level.getEntity(uuid);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Object resolveClientEntity(Minecraft mc, PatchIdentity.Parsed identity) {
        if (!(mc.level instanceof net.minecraft.client.multiplayer.ClientLevel clientLevel)) {
            return null;
        }
        for (Entity entity : clientLevel.entitiesForRendering()) {
            if (identity.form().equals("entity-tag")
                    ? entity.entityTags().contains(identity.tag())
                    : identity.uuid().equals(entity.getUUID().toString())) {
                return entity;
            }
        }
        return null;
    }

    private static Object resolveBlockEntity(IntegratedServer server, PatchIdentity.Parsed identity) {
        if (server == null) {
            System.out.println("[ToolkitPatch] blockentity id=" + identity.render()
                    + " reason=no integrated server; a client block entity is a mirror and is not saved");
            return null;
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION,
                Identifier.parse(identity.dimension())));
        if (level == null) {
            System.out.println("[ToolkitPatch] blockentity id=" + identity.render()
                    + " reason=no loaded level " + identity.dimension());
            return null;
        }
        BlockEntity blockEntity = level.getBlockEntity(new BlockPos(identity.x(), identity.y(), identity.z()));
        if (blockEntity == null) {
            System.out.println("[ToolkitPatch] blockentity id=" + identity.render()
                    + " reason=no block entity at that position (is the chunk loaded?)");
        }
        return blockEntity;
    }

    /** Runs once per client session, after the world exists. */
    public static void tickAutoApply(Minecraft mc) {
        if (!autoApplied && mc.level != null && mc.player != null && mc.getSingleplayerServer() != null) {
            autoApplied = true;
            Path path = file(mc);
            boolean requested = Boolean.getBoolean("toolkit.patches.autoapply");
            System.out.println("[ToolkitPatch] world-join file=" + path.toAbsolutePath()
                    + " exists=" + Files.exists(path) + " autoapply=" + requested);
            if (requested && Files.exists(path)) {
                applyFile(mc);
            }
        }
        tickEntityQueue(mc);
    }

    private static void tickEntityQueue(Minecraft mc) {
        synchronized (ENTITY_TASKS) {
            if (ENTITY_TASKS.isEmpty() || entityTaskInFlight) {
                return;
            }
            boolean pending = ENTITY_TASKS.stream().anyMatch(task -> !task.done);
            if (!pending) {
                if (!entitySummaryLogged) {
                    entitySummaryLogged = true;
                    System.out.println("[ToolkitPatch] entity-apply-summary applied=" + entityApplied
                            + " failed=" + entityFailed + " total=" + ENTITY_TASKS.size());
                }
                return;
            }
            if (++entityTicks > ENTITY_TIMEOUT_TICKS) {
                for (EntityTask task : ENTITY_TASKS) {
                    if (!task.done) {
                        task.done = true;
                        task.verdict = "entity did not load within " + ENTITY_TIMEOUT_TICKS + " ticks";
                        entityFailed++;
                        System.out.println("[ToolkitPatch] FAILED kind=entity id=" + task.record.rootId
                                + " path=" + task.record.displayPath + " reason=" + task.verdict);
                    }
                }
                return;
            }
            if (entityTicks % ENTITY_RETRY_EVERY_TICKS != 0) {
                return;
            }
            IntegratedServer server = mc.getSingleplayerServer();
            if (server == null || server.getPlayerList().getPlayers().isEmpty()) {
                return;
            }
            List<EntityTask> batch = new ArrayList<>();
            for (EntityTask task : ENTITY_TASKS) {
                if (!task.done) {
                    batch.add(task);
                }
            }
            entitySubmissions++;
            entityTaskInFlight = true;
            server.execute(() -> {
                try {
                    for (EntityTask task : batch) {
                        if (task.done) {
                            continue;
                        }
                        try {
                            applyEntityTask(mc, task);
                        } catch (Throwable failure) {
                            task.done = true;
                            task.verdict = "apply threw " + failure;
                            entityFailed++;
                            System.out.println("[ToolkitPatch] FAILED kind=entity id="
                                    + task.record.rootId + " path=" + task.record.displayPath
                                    + " reason=" + task.verdict);
                        }
                    }
                } finally {
                    entityTaskInFlight = false;
                }
            });
        }
    }

    private static void applyEntityTask(Minecraft mc, EntityTask task) {
        PatchRecord record = task.record;
        PatchIdentity.Parsed identity;
        try {
            identity = PatchIdentity.parse(record.rootKind, record.rootId);
        } catch (IllegalArgumentException bad) {
            task.done = true;
            task.verdict = bad.getMessage();
            entityFailed++;
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " reason=" + task.verdict);
            return;
        }
        if (!identity.form().startsWith("entity-")) {
            task.done = true;
            task.verdict = "not an entity identity: " + identity.render();
            entityFailed++;
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " reason=" + task.verdict);
            return;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        Entity entity;
        if (identity.form().equals("entity-tag")) {
            EntityIdentity.TagLookup lookup = EntityIdentity.resolveTag(server, identity.tag());
            if (!lookup.ok()) {
                // Not loaded yet: leave the task pending for a later tick.
                return;
            }
            entity = lookup.entity();
        } else {
            entity = null;
            for (ServerLevel level : server.getAllLevels()) {
                Entity found = level.getEntity(UUID.fromString(identity.uuid()));
                if (found != null) {
                    entity = found;
                    break;
                }
            }
            if (entity == null) {
                return;
            }
        }
        if (record.path == null || record.path.isEmpty()) {
            task.done = true;
            task.verdict = "empty path";
            entityFailed++;
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " reason=" + task.verdict);
            return;
        }
        Segment last = record.path.get(record.path.size() - 1);
        Field field = Segment.FIELD.equals(last.kind)
                ? ReflectAccess.findField(entity.getClass(), last.field)
                : null;
        if (field != null && field.getType() == UUID.class) {
            applyUuidRecord(mc, task, entity, field, record);
            return;
        }
        SavedForm.Snapshot before = SavedForm.capture(entity);
        Patcher.ApplyResult result = Patcher.apply(entity, record, hookContext(mc));
        task.done = true;
        if (result.ok()) {
            entityApplied++;
            task.verdict = "ok";
            String persist = persistAfterEdit(entity, record, before);
            System.out.println("[ToolkitPatch] applied kind=entity id=" + record.rootId
                    + " path=" + record.displayPath + " value=" + record.value
                    + " mechanism=" + result.mechanism() + " detail=" + result.message()
                    + " persist={" + persist + "}");
        } else {
            entityFailed++;
            task.verdict = result.message();
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " path=" + record.displayPath + " reason=" + result.message());
        }
    }

    private static void applyUuidRecord(Minecraft mc, EntityTask task, Entity entity,
            Field field, PatchRecord record) {
        UUID desired;
        UUID expectedBefore = null;
        try {
            desired = UUID.fromString(record.value);
            if (record.beforeValue != null && !record.beforeValue.isBlank()) {
                expectedBefore = UUID.fromString(record.beforeValue);
            }
        } catch (RuntimeException bad) {
            task.done = true;
            task.verdict = "patch UUID text is invalid: " + bad.getMessage();
            entityFailed++;
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " reason=" + task.verdict);
            return;
        }
        Object currentRaw;
        try {
            currentRaw = ReflectAccess.read(entity, field);
        } catch (Throwable failure) {
            task.done = true;
            task.verdict = "cannot read the current uuid: " + failure;
            entityFailed++;
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " reason=" + task.verdict);
            return;
        }
        UUID current = (UUID) currentRaw;
        if (expectedBefore != null && !current.equals(expectedBefore) && !current.equals(desired)) {
            task.done = true;
            task.verdict = "identity mismatch: expected the entity to still have " + expectedBefore
                    + " but it has " + current + "; refusing to re-key a different entity";
            entityFailed++;
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " reason=" + task.verdict);
            return;
        }
        SavedForm.Snapshot before = SavedForm.capture(entity);
        if (current.equals(desired)) {
            task.done = true;
            boolean resolvable = entity.level().getEntity(desired) == entity
                    && (expectedBefore == null || entity.level().getEntity(expectedBefore) == null);
            task.verdict = "already applied (no-op) lookupConsistent=" + resolvable;
            if (resolvable) {
                entityApplied++;
                String persist = persistAfterEdit(entity, record, before);
                System.out.println("[ToolkitPatch] applied kind=entity id=" + record.rootId
                        + " path=" + record.displayPath + " detail=" + task.verdict
                        + " persist={" + persist + "}");
            } else {
                entityFailed++;
                System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                        + " path=" + record.displayPath + " reason=" + task.verdict);
            }
            return;
        }
        EntityIdentity.Outcome outcome = EntityIdentity.rewriteUuid(entity, field, desired, mc);
        task.done = true;
        if (outcome.ok()) {
            entityApplied++;
            task.verdict = "ok";
            String persist = persistAfterEdit(entity, record, before);
            System.out.println("[ToolkitPatch] applied kind=entity id=" + record.rootId
                    + " path=" + record.displayPath + " value=" + record.value
                    + " mechanism=" + outcome.mechanism() + " detail=" + outcome.message()
                    + " persist={" + persist + "}");
        } else {
            entityFailed++;
            task.verdict = outcome.message();
            System.out.println("[ToolkitPatch] FAILED kind=entity id=" + record.rootId
                    + " path=" + record.displayPath + " reason=" + outcome.message());
        }
    }

    /** True when every queued entity patch has reached a final verdict. */
    public static boolean entityApplyDone() {
        synchronized (ENTITY_TASKS) {
            if (ENTITY_TASKS.isEmpty()) {
                return true;
            }
            return ENTITY_TASKS.stream().allMatch(task -> task.done);
        }
    }

    public static int entityApplied() {
        synchronized (ENTITY_TASKS) {
            return entityApplied;
        }
    }

    public static int entityFailed() {
        synchronized (ENTITY_TASKS) {
            return entityFailed;
        }
    }

    public static int entityQueued() {
        synchronized (ENTITY_TASKS) {
            return ENTITY_TASKS.size();
        }
    }

    public static String entityVerdicts() {
        synchronized (ENTITY_TASKS) {
            StringBuilder out = new StringBuilder();
            for (EntityTask task : ENTITY_TASKS) {
                if (out.length() > 0) {
                    out.append(" | ");
                }
                out.append(task.record.rootId).append('/').append(task.record.displayPath)
                        .append(": ").append(task.verdict);
            }
            return out.toString();
        }
    }
}
