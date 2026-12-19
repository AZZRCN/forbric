package dev.toolkit.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import dev.toolkit.core.ReflectAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code toolkit/globals.json}: registry/global data applied at load time.
 *
 * <h2>Why this file is labelled "requires the mod"</h2>
 *
 * <p>Block hardness is a field of the block's {@code BlockState} objects built
 * from the block registry. Registry data is created when the game starts; it is
 * <b>not</b> in any world save, so a mutation of it cannot survive removing the
 * mod. The toolkit says that in the UI instead of calling it persistence. A pack
 * author ships {@code globals.json} next to the mod; a world that no longer has
 * the mod gets vanilla values back.
 *
 * <p>The editor still keeps its generic rule: the config names the registry id
 * and the field, and the write goes through the same {@link ReflectAccess} path
 * as an in-game edit (final field => {@code Unsafe}, reported per write). No
 * per-block table exists.
 *
 * <h2>Honest limits</h2>
 *
 * <ul>
 *   <li>Fields whose value javac constant-folded into callers cannot be changed
 *       observably; {@code destroySpeed} is assigned from the block's properties
 *       in the constructor and is observable (measured in spike 1).</li>
 *   <li>Item stack size is not implemented: in this build it is a data component
 *       ({@code minecraft:max_stack_size}) on each item, not one registry field.
 *       Writing it generically would be a different, per-item write and is not
 *       claimed.</li>
 *   <li>Applied once per JVM at server start; if another mod rebuilds a block
 *       state afterwards the value can be lost. Reload with the UI button or
 *       restart.</li>
 * </ul>
 */
public final class Globals {

    /** One entry of globals.json. */
    public static final class Entry {
        public String kind = "";
        public String id = "";
        public String field = "destroySpeed";
        public String value = "";
        public String note = "";
    }

    /** The file. */
    public static final class File {
        public int format = 1;
        public String note = "";
        public List<Entry> globals = new ArrayList<>();
    }

    /** One applied (or refused) entry, with what actually happened. */
    public record Applied(String id, String kind, String field, String before, String after,
            String mechanism, boolean ok, String message) {

        public String line() {
            if (!this.ok) {
                return I18n.s("toolkit.globals.row.refused", this.kind, this.id, this.message);
            }
            return I18n.s("toolkit.globals.row.applied", this.kind, this.id, this.field,
                    this.before, this.after, this.mechanism);
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<Applied> APPLIED = new ArrayList<>();
    private static boolean appliedOnce;
    private static String lastStatus = I18n.s("toolkit.globals.notloaded");

    private Globals() {}

    public static Path file(Minecraft mc) {
        String override = System.getProperty("toolkit.globals.file", "");
        if (!override.isBlank()) {
            return Path.of(override);
        }
        if (mc != null && mc.gameDirectory != null) {
            return mc.gameDirectory.toPath().resolve("toolkit").resolve("globals.json");
        }
        return Path.of("toolkit", "globals.json");
    }

    public static synchronized List<Applied> applied() {
        return new ArrayList<>(APPLIED);
    }

    public static synchronized String status() {
        return lastStatus;
    }

    /**
     * Applies the file once. Called from the server-started event (the world has
     * a live registry by then) and can be re-run from the UI.
     */
    public static synchronized void applyIfPresent(Minecraft mc, String trigger) {
        if (appliedOnce) {
            return;
        }
        appliedOnce = true;
        apply(mc, trigger);
    }

    /** Re-reads and re-applies the file; idempotent because the same value is written. */
    public static synchronized void reload(Minecraft mc, String trigger) {
        apply(mc, trigger);
    }

    private static void apply(Minecraft mc, String trigger) {
        Path path = file(mc);
        APPLIED.clear();
        if (!Files.exists(path)) {
            lastStatus = I18n.s("toolkit.globals.absent", path.toAbsolutePath());
            System.out.println("[ToolkitGlobals] " + lastStatus + " trigger=" + trigger);
            return;
        }
        File file;
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            file = GSON.fromJson(reader, File.class);
        } catch (IOException | JsonSyntaxException failure) {
            lastStatus = I18n.s("toolkit.globals.invalid", failure.getMessage());
            System.out.println("[ToolkitGlobals] " + lastStatus + " file=" + path.toAbsolutePath());
            return;
        }
        if (file == null || file.globals == null) {
            lastStatus = I18n.s("toolkit.globals.nolist");
            System.out.println("[ToolkitGlobals] " + lastStatus);
            return;
        }
        int ok = 0;
        int refused = 0;
        for (Entry entry : file.globals) {
            Applied result = applyOne(entry);
            APPLIED.add(result);
            if (result.ok()) {
                ok++;
            } else {
                refused++;
            }
            System.out.println("[ToolkitGlobals] " + result.line() + " file=" + path.toAbsolutePath()
                    + " trigger=" + trigger);
        }
        lastStatus = I18n.s("toolkit.globals.applied", ok, refused, trigger);
        System.out.println("[ToolkitGlobals] " + lastStatus);
    }

    private static Applied applyOne(Entry entry) {
        if (entry == null || entry.kind == null) {
            return new Applied("?", "?", "?", "", "", "none", false, "entry has no kind");
        }
        try {
            return switch (entry.kind) {
                case "block_hardness" -> applyBlockHardness(entry);
                default -> new Applied(entry.id, entry.kind, entry.field, "", "", "none", false,
                        "unsupported globals kind '" + entry.kind
                                + "' (this build implements block_hardness)");
            };
        } catch (Throwable failure) {
            return new Applied(entry.id, entry.kind, entry.field, "", "", "none", false,
                    "apply threw " + failure);
        }
    }

    private static Applied applyBlockHardness(Entry entry) {
        if (entry.id == null || entry.id.isBlank()) {
            return new Applied("?", entry.kind, entry.field, "", "", "none", false, "entry has no id");
        }
        Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(entry.id));
        if (block == null) {
            return new Applied(entry.id, entry.kind, entry.field, "", "", "none", false,
                    "no block with registry id " + entry.id);
        }
        BlockState state = block.defaultBlockState();
        String fieldName = entry.field == null || entry.field.isBlank() ? "destroySpeed" : entry.field;
        Field field = findField(state.getClass(), fieldName);
        if (field == null) {
            return new Applied(entry.id, entry.kind, fieldName, "", "", "none", false,
                    "no field '" + fieldName + "' on " + state.getClass().getName());
        }
        Object parsed;
        try {
            parsed = dev.toolkit.core.Values.parse(entry.value, field.getType());
        } catch (RuntimeException bad) {
            return new Applied(entry.id, entry.kind, fieldName, "", entry.value, "none", false,
                    "value '" + entry.value + "' is not a " + field.getType().getSimpleName());
        }
        Object before = ReflectAccess.read(state, field);
        ReflectAccess.WriteResult result = ReflectAccess.write(state, field, parsed);
        // Read the consumer the break logic uses, so the log shows the effect and
        // not just the field storage. Some block implementations dereference the
        // getter arguments, so this is best-effort and says so.
        String consumed;
        try {
            consumed = String.valueOf(state.getDestroySpeed(null, null));
        } catch (Throwable failure) {
            consumed = "consumer-unreadable(" + failure.getClass().getSimpleName() + ")";
        }
        return new Applied(entry.id, entry.kind, fieldName, String.valueOf(before),
                String.valueOf(result.after()) + " consumer=" + consumed, result.mechanism(), true,
                entry.note == null ? "" : entry.note);
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    return field;
                }
            }
        }
        return null;
    }
}
