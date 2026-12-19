package dev.toolkit.client;

import dev.toolkit.core.rules.DataScope;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;

import java.util.ArrayList;
import java.util.List;

/**
 * "What the server sent": the block-entity state the client already holds,
 * serialized by the game's own {@link BlockEntity#getUpdateTag} - the exact
 * method the server calls to fill the chunk packet and the block-entity update
 * packet.
 *
 * <p>This view makes the sync boundary readable instead of assumed:
 * <ul>
 *   <li>a <b>spawner</b> arrives with {@code SpawnData} and the delay fields, but
 *       vanilla <b>strips {@code SpawnPotentials}</b> in
 *       {@code SpawnerBlockEntity.getUpdateTag} (bytecode in
 *       {@code evidence/predict-2026-12-05/bytecode/});</li>
 *   <li>a <b>loot container</b> arrives with an <b>empty</b> update tag:
 *       {@code RandomizableContainerBlockEntity} overrides neither
 *       {@code getUpdateTag} nor {@code getUpdatePacket}, so {@code LootTable}
 *       and {@code LootTableSeed} never reach a client. That is why the loot
 *       prediction is singleplayer-only and the UI says so.</li>
 * </ul>
 *
 * <p>Nothing here asks the server anything: it serializes the client-side
 * object that was loaded from the packet. All labels are translation keys.
 */
public final class ServerDataView {

    /** Body lines starting with this are section headings; the screen strips it. */
    public static final String HEADING = "##";

    /** A block-entity tag the client received, plus the one-line honesty note. */
    public record View(String subject, BlockPos pos, boolean hasTag, DataScope scope,
            List<String> lines) {
        public View {
            lines = List.copyOf(lines);
        }
    }

    private ServerDataView() {}

    public static View read(Minecraft mc, BlockPos pos) {
        if (mc.level == null || pos == null) {
            return new View(I18n.s("toolkit.serverdata.subject.none"), pos, false, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.serverdata.missing.world")));
        }
        BlockEntity blockEntity = mc.level.getBlockEntity(pos);
        if (blockEntity == null) {
            return new View(I18n.s("toolkit.serverdata.subject.none.at", pos.toShortString()), pos,
                    false, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.serverdata.missing.blockentity", pos.toShortString())));
        }
        CompoundTag tag = blockEntity.getUpdateTag(mc.level.registryAccess());
        List<String> lines = new ArrayList<>();
        lines.add(HEADING + I18n.s("toolkit.serverdata.blockentity",
                blockEntity.getClass().getSimpleName(), pos.toShortString()));
        lines.add(I18n.s("toolkit.serverdata.updateTag",
                tag.isEmpty() ? I18n.s("toolkit.serverdata.updateTag.empty")
                        : I18n.s("toolkit.serverdata.updateTag.keys", tag.size(),
                                String.join(", ", tag.keySet()))));
        if (!tag.isEmpty()) {
            for (String line : chunks(tag.toString(), 96)) {
                lines.add(line);
            }
        }

        if (blockEntity instanceof RandomizableContainer container) {
            lines.add(HEADING + I18n.s("toolkit.serverdata.loot.heading"));
            lines.add(I18n.s("toolkit.serverdata.loot.table", container.getLootTable()));
            lines.add(I18n.s("toolkit.serverdata.loot.seed", container.getLootTableSeed()));
            lines.add(I18n.s("toolkit.serverdata.loot.honesty"));
        }
        if (blockEntity instanceof SpawnerBlockEntity) {
            lines.add(HEADING + I18n.s("toolkit.serverdata.spawner.heading"));
            lines.add(I18n.s("toolkit.serverdata.spawner.potentials",
                    tag.contains("SpawnPotentials")));
            Tag spawnData = tag.get("SpawnData");
            lines.add(I18n.s("toolkit.serverdata.spawner.spawnData",
                    spawnData == null ? I18n.s("toolkit.serverdata.absent") : spawnData));
        }
        return new View(I18n.s("toolkit.serverdata.subject.at",
                blockEntity.getClass().getSimpleName(), pos.toShortString()), pos,
                !tag.isEmpty(), DataScope.SYNCED_TO_CLIENT, lines);
    }

    /** Splits a long NBT string so the narrow GUI can show all of it, paged. */
    private static List<String> chunks(String text, int width) {
        List<String> chunks = new ArrayList<>();
        for (int start = 0; start < text.length(); start += width) {
            chunks.add(text.substring(start, Math.min(text.length(), start + width)));
        }
        return chunks;
    }
}
