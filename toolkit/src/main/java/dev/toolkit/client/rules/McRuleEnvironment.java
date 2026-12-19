package dev.toolkit.client.rules;

import dev.toolkit.core.rules.AttributeEffect;
import dev.toolkit.core.rules.ModifierOperation;
import dev.toolkit.core.rules.RuleCatalog;
import dev.toolkit.core.rules.RuleEnvironment;
import dev.toolkit.core.rules.RuleFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The live-game half of the rules environment: turns logical attribute keys into
 * real attribute modifiers, applies them to both the client player and the
 * integrated-server player, and maps flags onto {@link RuleFlags}.
 *
 * <p>Attribute modifiers are the preferred mechanism: {@code addOrUpdateTransientModifier}
 * with a stable id is naturally idempotent, and removing that id restores the
 * base value without any saved original. Nothing here writes world data.
 */
public final class McRuleEnvironment implements RuleEnvironment {

    private final Minecraft minecraft;
    private final Map<String, Holder<Attribute>> attributes = new LinkedHashMap<>();

    public McRuleEnvironment(Minecraft minecraft) {
        this.minecraft = minecraft;
        this.attributes.put(RuleCatalog.ATTR_MOVEMENT_SPEED, Attributes.MOVEMENT_SPEED);
        this.attributes.put(RuleCatalog.ATTR_JUMP_STRENGTH, Attributes.JUMP_STRENGTH);
        this.attributes.put(RuleCatalog.ATTR_STEP_HEIGHT, Attributes.STEP_HEIGHT);
        this.attributes.put(RuleCatalog.ATTR_BLOCK_REACH, Attributes.BLOCK_INTERACTION_RANGE);
        this.attributes.put(RuleCatalog.ATTR_ENTITY_REACH, Attributes.ENTITY_INTERACTION_RANGE);
        this.attributes.put(RuleCatalog.ATTR_BLOCK_BREAK_SPEED, Attributes.BLOCK_BREAK_SPEED);
    }

    public Minecraft minecraft() {
        return this.minecraft;
    }

    /** Runs on the integrated-server thread if one exists; otherwise runs immediately. */
    public void onServer(Runnable action) {
        IntegratedServer server = this.minecraft.getSingleplayerServer();
        if (server == null) {
            action.run();
        } else {
            server.execute(action);
        }
    }

    /** The integrated-server player matching the local client player, or null. */
    public ServerPlayer serverPlayer() {
        IntegratedServer server = this.minecraft.getSingleplayerServer();
        Player client = this.minecraft.player;
        if (server == null || client == null) {
            return null;
        }
        UUID id = client.getUUID();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.getUUID().equals(id)) {
                return player;
            }
        }
        return null;
    }

    @Override
    public void addModifier(AttributeEffect effect) {
        Player client = this.minecraft.player;
        if (client != null) {
            apply(client, effect);
        }
        IntegratedServer server = this.minecraft.getSingleplayerServer();
        if (server != null) {
            UUID id = client == null ? null : client.getUUID();
            server.execute(() -> {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (id == null || player.getUUID().equals(id)) {
                        apply(player, effect);
                    }
                }
            });
        }
    }

    @Override
    public void removeModifier(AttributeEffect effect) {
        Player client = this.minecraft.player;
        if (client != null) {
            remove(client, effect);
        }
        IntegratedServer server = this.minecraft.getSingleplayerServer();
        if (server != null) {
            UUID id = client == null ? null : client.getUUID();
            server.execute(() -> {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (id == null || player.getUUID().equals(id)) {
                        remove(player, effect);
                    }
                }
            });
        }
    }

    private void apply(Player player, AttributeEffect effect) {
        Holder<Attribute> attribute = this.attributes.get(effect.attribute());
        if (attribute == null) {
            log("unknown attribute key " + effect.attribute());
            return;
        }
        AttributeInstance instance = player.getAttribute(attribute);
        if (instance == null) {
            return;
        }
        instance.addOrUpdateTransientModifier(new AttributeModifier(
                Identifier.parse(effect.modifierId()),
                effect.amount(),
                operation(effect.operation())));
    }

    private void remove(Player player, AttributeEffect effect) {
        Holder<Attribute> attribute = this.attributes.get(effect.attribute());
        if (attribute == null) {
            return;
        }
        AttributeInstance instance = player.getAttribute(attribute);
        if (instance != null) {
            instance.removeModifier(Identifier.parse(effect.modifierId()));
        }
    }

    private static AttributeModifier.Operation operation(ModifierOperation operation) {
        return switch (operation) {
            case ADD_VALUE -> AttributeModifier.Operation.ADD_VALUE;
            case ADD_MULTIPLIED_BASE -> AttributeModifier.Operation.ADD_MULTIPLIED_BASE;
            case ADD_MULTIPLIED_TOTAL -> AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL;
        };
    }

    @Override
    public void setFlag(String flag, boolean value) {
        RuleFlags.set(flag, value);
    }

    @Override
    public boolean flag(String flag) {
        return RuleFlags.get(flag);
    }

    @Override
    public void log(String message) {
        System.out.println("[ToolkitRules] " + message);
    }

    /**
     * Marks every chunk section around the player for recompilation. Used when a
     * render rule changes what a section compiles to; it does not touch world
     * data, only the compiled meshes.
     */
    public void markSectionsDirty() {
        ClientLevel level = this.minecraft.level;
        if (level == null || this.minecraft.player == null) {
            return;
        }
        int sx = this.minecraft.player.blockPosition().getX() >> 4;
        int sy = this.minecraft.player.blockPosition().getY() >> 4;
        int sz = this.minecraft.player.blockPosition().getZ() >> 4;
        level.setSectionRangeDirty(sx - 8, sy - 6, sz - 8, sx + 8, sy + 6, sz + 8);
        log("marked sections dirty around " + sx + "," + sy + "," + sz);
    }
}
