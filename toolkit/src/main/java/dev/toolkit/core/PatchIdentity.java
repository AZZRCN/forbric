package dev.toolkit.core;

import java.util.UUID;

/**
 * Parses and renders the {@code rootKind}/{@code rootId} pair a patch file uses
 * to name its target.
 *
 * <p>The rule is "stable in the save", not "stable in this JVM":
 *
 * <table>
 *   <caption>identity forms</caption>
 *   <tr><th>rootKind</th><th>rootId</th><th>why it survives a restart</th></tr>
 *   <tr><td>{@code entity}</td><td>{@code tag:<scoreboard tag>}</td>
 *       <td>the tag is written to the entity's own NBT ({@code Tags})</td></tr>
 *   <tr><td>{@code entity}</td><td>{@code uuid:<uuid>}</td>
 *       <td>the UUID is written to the entity's own NBT, but it cannot be used
 *           when the patch's value <em>is</em> the UUID (the old id would not
 *           exist after the patch); use a tag for that case</td></tr>
 *   <tr><td>{@code blockentity}</td><td>{@code <dimension>@<x>,<y>,<z>}</td>
 *       <td>the block entity is stored at that position in that dimension's
 *           chunk region</td></tr>
 *   <tr><td>{@code blockstate}</td><td>{@code <namespace:path>}</td>
 *       <td>registry id; registry data is not save-backed (see the UI label)</td></tr>
 *   <tr><td>{@code player}</td><td>{@code player:<uuid>} or
 *       {@code player:<name>}</td>
 *       <td>the player data file is keyed by UUID; the name resolves through the
 *           server's player list / usercache</td></tr>
 *   <tr><td>{@code level}</td><td>{@code <dimension id>}</td>
 *       <td>level.dat plus the per-dimension SavedData files</td></tr>
 * </table>
 *
 * <p>This class is Minecraft-free so the offline gate can test every accepted
 * form and every refusal without a game.
 */
public final class PatchIdentity {

    public static final String KIND_ENTITY = "entity";
    public static final String KIND_BLOCK_STATE = "blockstate";
    public static final String KIND_BLOCK_ENTITY = "blockentity";
    public static final String KIND_PLAYER = "player";
    public static final String KIND_LEVEL = "level";

    /** The parsed identity. Fields are null/blank when the form does not use them. */
    public record Parsed(String rootKind, String form, String dimension,
            int x, int y, int z, String tag, String uuid, String player) {

        public boolean hasPosition() {
            return this.form.equals("blockentity");
        }

        /** Renders the exact form accepted by {@link #parse(String, String)}. */
        public String render() {
            return switch (this.form) {
                case "entity-tag" -> "tag:" + this.tag;
                case "entity-uuid" -> "uuid:" + this.uuid;
                case "blockentity" -> this.dimension + "@" + this.x + "," + this.y + "," + this.z;
                case "player" -> "player:" + this.player;
                case "level" -> this.dimension;
                default -> "";
            };
        }

        public String describe() {
            return switch (this.form) {
                case "entity-tag" -> "entity by tag '" + this.tag + "'";
                case "entity-uuid" -> "entity by uuid " + this.uuid;
                case "blockentity" -> "block entity " + this.dimension + " @" + this.x + "," + this.y + "," + this.z;
                case "player" -> "player " + this.player;
                case "level" -> "level " + this.dimension;
                case "blockstate" -> "block state " + this.uuid;
                default -> "unknown target";
            };
        }
    }

    private PatchIdentity() {}

    public static String entityTag(String tag) {
        if (tag == null || tag.isBlank()) {
            throw new IllegalArgumentException("empty entity tag");
        }
        return "tag:" + tag.trim();
    }

    public static String entityUuid(UUID uuid) {
        if (uuid == null) {
            throw new IllegalArgumentException("null entity uuid");
        }
        return "uuid:" + uuid;
    }

    public static String blockEntity(String dimension, int x, int y, int z) {
        if (dimension == null || dimension.isBlank()) {
            throw new IllegalArgumentException("empty dimension for block entity identity");
        }
        return dimension.trim() + "@" + x + "," + y + "," + z;
    }

    public static String player(UUID uuid) {
        return "player:" + uuid;
    }

    public static String player(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("empty player name");
        }
        return "player:" + name.trim();
    }

    /**
     * Parses a root id.
     *
     * @throws IllegalArgumentException with a user-facing reason when the id
     *         cannot name a save-stable target.
     */
    public static Parsed parse(String rootKind, String rootId) {
        if (rootKind == null || rootKind.isBlank()) {
            throw new IllegalArgumentException("patch has no rootKind");
        }
        String kind = rootKind.trim();
        String id = rootId == null ? "" : rootId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("patch has an empty rootId");
        }
        return switch (kind) {
            case KIND_ENTITY -> parseEntity(id);
            case KIND_BLOCK_ENTITY -> parseBlockEntity(id);
            case KIND_BLOCK_STATE -> new Parsed(KIND_BLOCK_STATE, "blockstate", null, 0, 0, 0,
                    null, id, null);
            case KIND_PLAYER -> parsePlayer(id);
            case KIND_LEVEL -> new Parsed(KIND_LEVEL, "level", id, 0, 0, 0, null, null, null);
            default -> throw new IllegalArgumentException("unknown rootKind '" + kind + "'");
        };
    }

    private static Parsed parseEntity(String id) {
        if (id.startsWith("tag:")) {
            String tag = id.substring(4).trim();
            if (tag.isEmpty()) {
                throw new IllegalArgumentException("entity tag identity has no tag text");
            }
            if (tag.contains(" ")) {
                throw new IllegalArgumentException("entity tag '" + tag + "' contains a space");
            }
            return new Parsed(KIND_ENTITY, "entity-tag", null, 0, 0, 0, tag, null, null);
        }
        if (id.startsWith("uuid:")) {
            String text = id.substring(5).trim();
            return new Parsed(KIND_ENTITY, "entity-uuid", null, 0, 0, 0, null, validUuid(text), null);
        }
        throw new IllegalArgumentException(
                "entity identity must be tag:<tag> or uuid:<uuid>; '" + id + "' is neither");
    }

    private static Parsed parseBlockEntity(String id) {
        int at = id.indexOf('@');
        if (at <= 0 || at == id.length() - 1) {
            throw new IllegalArgumentException(
                    "block entity identity must be <dimension>@<x>,<y>,<z>; '" + id + "' does not match");
        }
        String dimension = id.substring(0, at);
        String[] parts = id.substring(at + 1).split(",");
        if (parts.length != 3) {
            throw new IllegalArgumentException("block entity identity needs three coordinates: '" + id + "'");
        }
        int x;
        int y;
        int z;
        try {
            x = Integer.parseInt(parts[0].trim());
            y = Integer.parseInt(parts[1].trim());
            z = Integer.parseInt(parts[2].trim());
        } catch (NumberFormatException bad) {
            throw new IllegalArgumentException("block entity coordinates are not integers: '" + id + "'");
        }
        return new Parsed(KIND_BLOCK_ENTITY, "blockentity", dimension, x, y, z, null, null, null);
    }

    private static Parsed parsePlayer(String id) {
        String text = id.startsWith("player:") ? id.substring("player:".length()).trim() : id;
        if (text.isEmpty()) {
            throw new IllegalArgumentException("player identity has no name/uuid");
        }
        UUID uuid = null;
        try {
            uuid = UUID.fromString(text);
        } catch (IllegalArgumentException notUuid) {
            uuid = null;
        }
        return new Parsed(KIND_PLAYER, "player", null, 0, 0, 0, null,
                uuid == null ? null : uuid.toString(), uuid == null ? text : null);
    }

    private static String validUuid(String text) {
        try {
            return UUID.fromString(text).toString();
        } catch (IllegalArgumentException bad) {
            throw new IllegalArgumentException("'" + text + "' is not a UUID");
        }
    }
}
