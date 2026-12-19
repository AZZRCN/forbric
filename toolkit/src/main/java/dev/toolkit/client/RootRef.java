package dev.toolkit.client;

import dev.toolkit.core.PatchIdentity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.List;

/**
 * A patchable target: a stable game-side identity plus the live root object the
 * tree is built on.
 *
 * <p><b>The save-side rule.</b> In singleplayer the client has its own copies of
 * the player, the level and every entity. Those copies are what the client
 * renders; they are never written to the save. Every root is therefore resolved
 * to the <b>integrated-server</b> instance when this client owns one:
 *
 * <ul>
 *   <li>{@code player} is the {@code ServerPlayer} from the player list (the
 *       {@code LocalPlayer} shares the UUID but not the inventory object);</li>
 *   <li>{@code level} is the {@code ServerLevel} for the current dimension
 *       ({@code mc.level} is the {@code ClientLevel}, whose fields are not
 *       serialised);</li>
 *   <li>{@code entity} is the server entity (see {@link EntityIdentity});</li>
 *   <li>{@code blockentity} is the server level's block entity at the hit
 *       position.</li>
 * </ul>
 *
 * <p>A root that is only a client mirror is marked {@code serverSide=false}; the
 * patch export refuses it (a client-mirror write cannot be re-applied by another
 * person and cannot persist).
 */
public record RootRef(String kind, String id, Object value, String label, boolean serverSide) {

    public static List<RootRef> collect(Minecraft mc) {
        List<RootRef> roots = new ArrayList<>();
        IntegratedServer server = mc.getSingleplayerServer();

        if (mc.player != null) {
            Player serverPlayer = server == null ? null
                    : server.getPlayerList().getPlayer(mc.player.getUUID());
            if (serverPlayer != null) {
                roots.add(new RootRef("player", serverPlayer.getUUID().toString(), serverPlayer,
                        "Player (" + serverPlayer.getScoreboardName() + ", server)", true));
            } else {
                roots.add(new RootRef("player", mc.player.getUUID().toString(), mc.player,
                        "Player (" + mc.player.getName().getString() + ", client mirror only)", false));
            }
        }
        if (mc.level != null) {
            Identifier dimension = mc.level.dimension().identifier();
            ServerLevel serverLevel = server == null ? null : server.getLevel(mc.level.dimension());
            if (serverLevel != null) {
                roots.add(new RootRef("level", dimension.toString(), serverLevel,
                        "Level (" + dimension + ", server)", true));
            } else {
                roots.add(new RootRef("level", dimension.toString(), mc.level,
                        "Level (" + dimension + ", client mirror only)", false));
            }
        }
        HitResult hit = mc.hitResult;
        if (hit instanceof BlockHitResult blockHit && mc.level != null) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = mc.level.getBlockState(pos);
            Identifier blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            roots.add(new RootRef("blockstate", blockId == null ? "unknown" : blockId.toString(), state,
                    "BlockState (" + (blockId == null ? "?" : blockId) + " @ " + pos.toShortString() + ")",
                    false));
            BlockEntity serverBlockEntity = null;
            ServerLevel serverLevel = server == null ? null : server.getLevel(mc.level.dimension());
            if (serverLevel != null) {
                serverBlockEntity = serverLevel.getBlockEntity(pos);
            }
            if (serverBlockEntity != null) {
                String dimension = mc.level.dimension().identifier().toString();
                roots.add(new RootRef("blockentity", PatchIdentity.blockEntity(dimension,
                        pos.getX(), pos.getY(), pos.getZ()), serverBlockEntity,
                        "BlockEntity (" + serverBlockEntity.getType() + " @ " + pos.toShortString() + ", server)",
                        true));
            }
        }
        if (hit instanceof EntityHitResult entityHit) {
            Entity clientEntity = entityHit.getEntity();
            Entity serverEntity = serverEntity(mc, clientEntity);
            if (serverEntity != null) {
                roots.add(new RootRef("entity", clientEntity.getUUID().toString(), serverEntity,
                        "Entity (" + serverEntity.getType() + " " + clientEntity.getUUID()
                                + ", server)", true));
            } else {
                roots.add(new RootRef("entity", clientEntity.getUUID().toString(), clientEntity,
                        "Entity (" + clientEntity.getType() + " " + clientEntity.getUUID()
                                + ", client mirror only)", false));
            }
        }
        return roots;
    }

    /** The integrated server's instance of the entity the client is looking at. */
    public static Entity serverEntity(Minecraft mc, Entity clientEntity) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null || clientEntity == null) {
            return null;
        }
        for (ServerLevel level : server.getAllLevels()) {
            Entity found = level.getEntity(clientEntity.getUUID());
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * The identity written to the patch file. Block states use their registry id;
     * block entities use dimension+position; entities use a persisted scoreboard
     * tag (a UUID is only a fallback, and is wrong when the value being edited is
     * the UUID); players use their UUID; levels use their dimension id.
     */
    public String patchRootId(Minecraft mc) {
        return switch (this.kind) {
            case "entity" -> this.value instanceof Entity entity && this.serverSide
                    ? EntityIdentity.patchRootId(mc, entity)
                    : this.id;
            case "player" -> PatchIdentity.player(java.util.UUID.fromString(this.id));
            case "blockentity" -> this.id;
            case "level" -> this.id;
            default -> this.id;
        };
    }

    /**
     * Stable enough to survive a restart for the roots this toolkit exports.
     *
     * <p>A block state is registry data, not save data: it is re-applicable but
     * the UI labels it "requires the mod". Every other kind must be the
     * integrated-server instance, because a client-mirror write would not be
     * saved (and would not reproduce on another person's copy of the world).
     */
    public boolean reApplicable() {
        if (this.kind.equals("blockstate")) {
            return true;
        }
        return (this.kind.equals("player") || this.kind.equals("level")
                || this.kind.equals("entity") || this.kind.equals("blockentity"))
                && this.serverSide;
    }
}
