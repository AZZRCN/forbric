package dev.toolkit.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.PrimaryLevelData;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Routes an edit into the game's own save path, and reports whether the edit is
 * actually in the object's serialised form.
 *
 * <h2>Why a routing layer instead of writing a side file</h2>
 *
 * <p>Every save-backed datum in this build is written by the game from a live
 * object at save time:
 *
 * <ul>
 *   <li><b>entity</b>: {@code Entity.save} is called for every loaded entity by
 *       {@code PersistentEntitySectionManager} on autosave and on
 *       {@code MinecraftServer.stopServer}; the NBT is produced from the live
 *       instance, so mutating the instance is the write.</li>
 *   <li><b>block entity</b>: {@code LevelChunk} writes the live block entity's
 *       {@code saveWithFullMetadata}; the chunk must be dirty for the chunk to
 *       be written, so {@code BlockEntity#setChanged()} (which calls
 *       {@code level.blockEntityChanged}) is invoked and the chunk marked
 *       unsaved.</li>
 *   <li><b>player</b>: {@code PlayerList.saveAll} writes
 *       {@code players/data/<uuid>.dat} from the live {@code ServerPlayer}.</li>
 *   <li><b>level.dat</b>: {@code PrimaryLevelData} is written from the live
 *       object by {@code saveAllChunks}.</li>
 *   <li><b>SavedData</b> ({@code weather.dat}, {@code game_rules.dat},
 *       {@code world_clocks.dat}, ...): only dirty instances are flushed, so the
 *       instance's {@code setDirty()} must be called. This build moved weather,
 *       gamerules and world time out of {@code level.dat} into these files; the
 *       editor discovers them by object graph, not by a class list.</li>
 * </ul>
 *
 * <h2>The client mirror trap (the reason "true persistence" needs this file)</h2>
 *
 * <p>In singleplayer the GUI's {@code mc.player} and {@code mc.level} are the
 * <b>client</b> copies. Writing them changes what is rendered and is never
 * saved. {@link RootRef} and {@code PatchStore} therefore resolve the
 * <b>integrated-server</b> instances; this class refuses a root that is not on
 * the server side instead of pretending a client-mirror write persisted.
 *
 * <h2>Direct file writes</h2>
 *
 * <p>This class never opens a save file. It only marks live objects dirty and
 * lets the game write. If a future write path has to touch a {@code .dat}
 * directly, it must back the file up first; there is no such path here.
 */
public final class Persistence {

    /** One write-through result, suitable for a log line and the author panel. */
    public record WriteThrough(boolean persisted, String route, String savedFormKind,
            List<String> savedFormPaths, String detail, String refusal) {

        public String line() {
            return I18n.s("toolkit.persist.state",
                    I18n.s(this.persisted ? "toolkit.persist.yes" : "toolkit.persist.no"),
                    this.route, this.savedFormKind,
                    SavedForm.render(this.savedFormPaths),
                    this.detail == null || this.detail.isBlank() ? ""
                            : I18n.s("toolkit.persist.detail", this.detail),
                    this.refusal == null || this.refusal.isBlank() ? ""
                            : I18n.s("toolkit.persist.reason", this.refusal));
        }
    }

    private Persistence() {}

    /**
     * Called immediately after a value write and after the patch's
     * {@code afterApply} hooks have run, so any derived value is repaired before
     * the save container is marked dirty.
     *
     * @param root   the resolved save-side object the write was applied to
     * @param before the saved-form capture taken before the write
     */
    public static WriteThrough afterWrite(Object root, SavedForm.Snapshot before, Minecraft mc) {
        if (root == null) {
            return new WriteThrough(false, "none", "none", List.of(), "",
                    "no save-side root to persist");
        }
        SavedForm.Snapshot after = SavedForm.capture(root);
        List<String> changed = SavedForm.diff(before, after, 24);
        String savedFormKind = after.supported() ? after.kind() : "unsupported";

        if (root instanceof ServerPlayer player) {
            // Checked before Entity: a ServerPlayer IS an Entity, but its data is
            // written by PlayerList, not by the entity manager.
            return persistPlayer(player, mc, changed, savedFormKind);
        }
        if (root instanceof Entity entity) {
            return persistEntity(entity, changed, savedFormKind);
        }
        if (root instanceof BlockEntity blockEntity) {
            return persistBlockEntity(blockEntity, changed, savedFormKind);
        }
        if (root instanceof ServerLevel level) {
            return persistLevel(level, changed, savedFormKind, mc);
        }
        if (root instanceof PrimaryLevelData data) {
            return new WriteThrough(true, "level.dat (live PrimaryLevelData)",
                    savedFormKind, changed,
                    "level.dat is written from this object by saveAllChunks; no dirty flag exists", "");
        }
        if (root instanceof SavedData savedData) {
            savedData.setDirty();
            return new WriteThrough(true, "SavedData#setDirty (" + savedData.getClass().getSimpleName() + ")",
                    savedFormKind, changed, "marked dirty; SavedDataStorage flushes it on save", "");
        }
        int marked = markSavedDataDirty(root, 4);
        return new WriteThrough(marked > 0, marked > 0
                ? "SavedData#setDirty x" + marked + " (discovered in the object graph)"
                : "no save anchor for " + root.getClass().getName(),
                savedFormKind, changed,
                marked > 0 ? "derived SavedData containers marked dirty" : "",
                marked > 0 ? "" : "this object is not serialised by any save path this editor knows;"
                        + " the edit is runtime-only");
    }

    private static WriteThrough persistEntity(Entity entity, List<String> changed, String kind) {
        if (!(entity.level() instanceof ServerLevel level)) {
            return new WriteThrough(false, "entity (client mirror)", kind, changed, "",
                    "the entity is not on the integrated server; its NBT is never written from here");
        }
        if (level.noSave()) {
            return new WriteThrough(false, "entity", kind, changed, "", "the world is marked noSave/read-only");
        }
        // The entity manager serialises every loaded entity at autosave and at
        // stopServer, so the instance is the write. Marking the chunk unsaved is
        // belt-and-braces for a chunk that is otherwise clean.
        LevelChunk chunk = level.getChunkAt(entity.blockPosition());
        chunk.markUnsaved();
        return new WriteThrough(true, "entity live-serialised (chunk " + chunk.getPos().x() + ","
                + chunk.getPos().z() + " marked unsaved)", kind, changed,
                "Entity.save writes this instance; verified in the saved form above", "");
    }

    private static WriteThrough persistBlockEntity(BlockEntity blockEntity, List<String> changed,
            String kind) {
        if (!(blockEntity.getLevel() instanceof ServerLevel level)) {
            return new WriteThrough(false, "block entity (client mirror)", kind, changed, "",
                    "the block entity is not on the integrated server; its NBT is never written from here");
        }
        if (level.noSave()) {
            return new WriteThrough(false, "block entity", kind, changed, "", "the world is marked noSave/read-only");
        }
        blockEntity.setChanged();
        LevelChunk chunk = level.getChunkAt(blockEntity.getBlockPos());
        chunk.markUnsaved();
        return new WriteThrough(true, "block entity setChanged + chunk unsaved", kind, changed,
                "LevelChunk writes this instance's saveWithFullMetadata", "");
    }

    private static WriteThrough persistPlayer(ServerPlayer player, Minecraft mc, List<String> changed,
            String kind) {
        if (mc.getSingleplayerServer() == null) {
            return new WriteThrough(false, "player (no integrated server)", kind, changed, "",
                    "a remote server's player file is not reachable from this client");
        }
        if (player.level().noSave()) {
            return new WriteThrough(false, "player", kind, changed, "", "the world is marked noSave/read-only");
        }
        // PlayerList.saveAll writes players/data/<uuid>.dat from the live
        // ServerPlayer. It is the public entry point; the per-player save is
        // protected, so all online players are flushed (idempotent).
        mc.getSingleplayerServer().getPlayerList().saveAll();
        return new WriteThrough(true, "PlayerList.saveAll -> players/data/<uuid>.dat", kind, changed,
                "player .dat written from the live ServerPlayer", "");
    }

    private static WriteThrough persistLevel(ServerLevel level, List<String> changed, String kind,
            Minecraft mc) {
        if (level.noSave()) {
            return new WriteThrough(false, "level", kind, changed, "", "the world is marked noSave/read-only");
        }
        // level.dat itself has no dirty bit: saveAllChunks rewrites it from the
        // live PrimaryLevelData. SavedData (weather/gamerules/clocks) does.
        int marked = markSavedDataDirty(level, 5);
        return new WriteThrough(true, "level live-serialised + SavedData#setDirty x" + marked,
                kind, changed,
                "level.dat written from PrimaryLevelData; " + marked
                        + " SavedData container(s) marked dirty", "");
    }

    /**
     * Finds {@code SavedData} instances reachable from {@code root} (identity
     * walk, bounded) and calls {@code setDirty()} on each. No class list: any
     * object extending {@code SavedData} counts.
     */
    public static int markSavedDataDirty(Object root, int maxDepth) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Object> queue = new ArrayList<>();
        List<Integer> depths = new ArrayList<>();
        queue.add(root);
        depths.add(0);
        int marked = 0;
        int visited = 0;
        Set<SavedData> dirty = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!queue.isEmpty() && visited < 600) {
            Object current = queue.remove(queue.size() - 1);
            int depth = depths.remove(depths.size() - 1);
            if (current == null || !seen.add(current)) {
                continue;
            }
            visited++;
            if (current instanceof SavedData data && depth > 0 && dirty.add(data)) {
                try {
                    data.setDirty();
                    marked++;
                } catch (Throwable ignored) {
                    // A SavedData whose setDirty refuses is not silently counted.
                }
            }
            if (depth >= maxDepth) {
                continue;
            }
            for (Field field : current.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type.isPrimitive() || type.isEnum() || type == String.class
                        || type == Class.class || type.getName().startsWith("java.")) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(current);
                    if (value == null) {
                        continue;
                    }
                    queue.add(value);
                    depths.add(depth + 1);
                } catch (Throwable ignored) {
                    // Inaccessible fields are skipped; the callers report how many
                    // containers were actually marked.
                }
            }
        }
        return marked;
    }

    /** Forces the game's own full save (used by the proof and by "Save now"). */
    public static boolean forceSave(Minecraft mc) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return false;
        }
        boolean result = server.saveEverything(false, true, true);
        System.out.println("[ToolkitPersist] SAVE-FORCED result=" + result
                + " players=" + server.getPlayerList().getPlayers().size());
        return result;
    }
}
