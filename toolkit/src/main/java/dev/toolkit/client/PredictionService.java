package dev.toolkit.client;

import dev.toolkit.client.rules.RulesClient;
import dev.toolkit.core.ReflectAccess;
import dev.toolkit.core.predict.EnchantEntry;
import dev.toolkit.core.predict.EnchantOffer;
import dev.toolkit.core.predict.LootItem;
import dev.toolkit.core.predict.Prediction;
import dev.toolkit.core.predict.SeedSource;
import dev.toolkit.core.rules.DataScope;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.RandomizableContainer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The game-facing half of the prediction layer: it reads the seed from a live
 * object and calls the game's OWN API with it.
 *
 * <p>Nothing here reimplements Minecraft's RNG, enchantment selection or loot
 * generation:
 * <ul>
 *   <li><b>Enchanting</b> invokes the game's own
 *       {@code EnchantmentMenu.getEnchantmentList(RegistryAccess, ItemStack, int, int)}
 *       on the client menu. That method uses the menu's own
 *       {@code RandomSource} and its own synced {@code enchantmentSeed} data
 *       slot, so the replay is the exact call the server makes when the offer is
 *       taken. The synced clue is used as a checksum: if the replay cannot
 *       reproduce the server's clue, no prediction is shown.</li>
 *   <li><b>Container loot</b> reads a {@code RandomizableContainer}'s loot table
 *       and {@code lootTableSeed} and calls {@code LootTable.fill(container,
 *       params, seed)} with the same CHEST params
 *       {@code RandomizableContainer.unpackLootTable} builds. In singleplayer
 *       the same process owns the integrated server, so the server-thread object
 *       is local data. A remote server never sends the loot table seed in the
 *       block-entity update tag, so there the prediction is UNAVAILABLE.</li>
 * </ul>
 */
public final class PredictionService {

    /** Cached reflection into the game's own private offer method (never reimplemented). */
    private static Method offerMethod;
    private static Field menuRandomField;
    private static String reflectionFailure;

    private PredictionService() {}

    // ------------------------------------------------------------- enchanting

    /**
     * Predict what each of the three slots would produce if taken now.
     *
     * <p>Seed source: the menu's {@code enchantmentSeed} {@code DataSlot}, which
     * vanilla synchronises to the client (it is what draws the rune names). This
     * makes the prediction available on a remote server too - and the clue
     * checksum proves the replay used the server's stream.
     */
    public static Prediction enchant(Minecraft mc) {
        String subject = I18n.s("toolkit.prediction.subject.enchanting");
        if (mc.player == null || mc.level == null) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.world")));
        }
        if (!(mc.player.containerMenu instanceof EnchantmentMenu menu)) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.menu")));
        }
        ItemStack input = menu.getSlot(0).getItem();
        if (input.isEmpty()) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.item")));
        }
        boolean anyCost = false;
        for (int slot = 0; slot < 3; slot++) {
            anyCost |= menu.costs[slot] > 0;
        }
        if (!anyCost) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.cost")));
        }
        if (resolveOfferMethod() == null) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.reflect", reflectionFailure)));
        }

        RegistryAccess registries = mc.level.registryAccess();
        Registry<Enchantment> enchantments = registries.lookupOrThrow(Registries.ENCHANTMENT);
        if (enchantments.get(EnchantmentTags.IN_ENCHANTING_TABLE).isEmpty()) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.tag")));
        }
        RandomSource menuRandom;
        try {
            menuRandom = (RandomSource) menuRandomField.get(menu);
        } catch (Throwable failure) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.random", String.valueOf(failure))));
        }

        List<EnchantOffer> offers = new ArrayList<>();
        boolean anyMismatch = false;
        for (int slot = 0; slot < 3; slot++) {
            int cost = menu.costs[slot];
            if (cost <= 0) {
                offers.add(new EnchantOffer(slot, 0, List.of(), "", EnchantOffer.NO_CLUE));
                continue;
            }
            List<EnchantmentInstance> list;
            try {
                list = invokeOffer(menu, registries, input, slot, cost);
            } catch (Throwable failure) {
                return Prediction.unavailable(subject, DataScope.ABSENT,
                        List.of(I18n.s("toolkit.prediction.missing.enchant.slot", slot + 1,
                                String.valueOf(failure))));
            }
            List<EnchantEntry> entries = new ArrayList<>();
            for (EnchantmentInstance instance : list) {
                String id = instance.enchantment().unwrapKey()
                        .map(key -> key.identifier().toString())
                        .orElse("<unregistered>");
                entries.add(new EnchantEntry(id,
                        Enchantment.getFullname(instance.enchantment(), instance.level()).getString(),
                        instance.level()));
            }

            String clueText = "";
            String clueState;
            if (list.isEmpty()) {
                // The server leaves the clue at -1 when its own list is empty.
                clueState = EnchantOffer.NO_CLUE;
            } else {
                int clueIndex = menuRandom.nextInt(list.size());
                EnchantmentInstance clueInstance = list.get(clueIndex);
                int replayedId = enchantments.asHolderIdMap().getId(clueInstance.enchantment());
                boolean matched = replayedId == menu.enchantClue[slot]
                        && clueInstance.level() == menu.levelClue[slot];
                clueText = Enchantment.getFullname(clueInstance.enchantment(), clueInstance.level()).getString();
                clueState = matched ? EnchantOffer.MATCHED : EnchantOffer.MISMATCH;
                anyMismatch |= !matched;
            }
            offers.add(new EnchantOffer(slot, cost, entries, clueText, clueState));
        }

        if (anyMismatch) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.enchant.clue")));
        }

        int seed = menu.getEnchantmentSeed();
        SeedSource source = new SeedSource(SeedSource.MENU_ENCHANTMENT_SEED, seed,
                DataScope.SYNCED_TO_CLIENT,
                I18n.s("toolkit.prediction.seed.location.menu"));
        List<String> verification = new ArrayList<>();
        verification.add(I18n.s("toolkit.prediction.verify.enchant.clue"));
        verification.add(I18n.s("toolkit.prediction.verify.enchant.item", input.getCount(),
                BuiltInRegistries.ITEM.getKey(input.getItem())));
        verification.add(I18n.s("toolkit.prediction.verify.enchant.costs", menu.costs[0],
                menu.costs[1], menu.costs[2]));
        return Prediction.enchants(subject, source, offers, verification);
    }

    private static Method resolveOfferMethod() {
        if (offerMethod != null) {
            return offerMethod;
        }
        if (reflectionFailure != null) {
            return null;
        }
        try {
            Method method = EnchantmentMenu.class.getDeclaredMethod("getEnchantmentList",
                    RegistryAccess.class, ItemStack.class, int.class, int.class);
            method.setAccessible(true);
            Field random = ReflectAccess.findField(EnchantmentMenu.class, "random");
            if (random == null) {
                throw new NoSuchFieldException("EnchantmentMenu.random");
            }
            random.setAccessible(true);
            offerMethod = method;
            menuRandomField = random;
            return offerMethod;
        } catch (Throwable failure) {
            reflectionFailure = failure.toString();
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<EnchantmentInstance> invokeOffer(EnchantmentMenu menu, RegistryAccess registries,
            ItemStack input, int slot, int cost) throws Exception {
        return (List<EnchantmentInstance>) offerMethod.invoke(menu, registries, input, slot, cost);
    }

    // ---------------------------------------------------------------- loot

    /** Predict a loaded container's loot from its own loot table and seed. */
    public static Prediction lootAt(Minecraft mc, BlockPos pos) {
        String subject = I18n.s("toolkit.prediction.subject.container", pos.toShortString());
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.world")));
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            // The honest remote answer: the vanilla protocol sends an update tag
            // in which RandomizableContainerBlockEntity writes neither LootTable
            // nor LootTableSeed, so the client simply does not have the seed.
            return Prediction.unavailable(subject, DataScope.REMOTE_ONLY, List.of(
                    I18n.s("toolkit.prediction.missing.loot.remote"),
                    I18n.s("toolkit.prediction.missing.loot.remote.inputs")));
        }
        ServerLevel serverLevel = server.getLevel(level.dimension());
        if (serverLevel == null) {
            return Prediction.unavailable(subject, DataScope.INTEGRATED_SERVER,
                    List.of(I18n.s("toolkit.prediction.missing.serverlevel",
                            level.dimension().identifier())));
        }
        // The replay must run on the server thread: it reads the server's block
        // entity and the reloadable loot registry, both owned by that thread.
        if (server.isSameThread()) {
            return replayLoot(server, serverLevel, pos, subject);
        }
        CompletableFuture<Prediction> answer = new CompletableFuture<>();
        server.execute(() -> {
            try {
                answer.complete(replayLoot(server, serverLevel, pos, subject));
            } catch (Throwable failure) {
                answer.completeExceptionally(failure);
            }
        });
        try {
            return answer.get(3, TimeUnit.SECONDS);
        } catch (Exception failure) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.timeout", String.valueOf(failure))));
        }
    }

    private static Prediction replayLoot(IntegratedServer server, ServerLevel level, BlockPos pos, String subject) {
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (!(blockEntity instanceof RandomizableContainer container)) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.loot.blockentity", pos.toShortString(),
                            blockEntity == null ? I18n.s("toolkit.prediction.none.blockentity")
                                    : blockEntity.getClass().getSimpleName())));
        }
        ResourceKey<LootTable> key = container.getLootTable();
        if (key == null) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.loot.pending", pos.toShortString())));
        }
        long seed = container.getLootTableSeed();
        if (seed == 0L) {
            return Prediction.unavailable(subject, DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.loot.seed", pos.toShortString())));
        }
        LootTable table = server.reloadableRegistries().getLootTable(key);
        if (table == LootTable.EMPTY) {
            return Prediction.unavailable(subject, DataScope.INTEGRATED_SERVER,
                    List.of(I18n.s("toolkit.prediction.missing.loot.table", key.identifier())));
        }

        ServerPlayer player = server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getUUID().equals(
                        Minecraft.getInstance().player == null ? null : Minecraft.getInstance().player.getUUID()))
                .findFirst()
                .orElseGet(() -> server.getPlayerList().getPlayers().isEmpty()
                        ? null : server.getPlayerList().getPlayers().get(0));
        LootParams.Builder params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos));
        if (player != null) {
            // Mirror RandomizableContainer.unpackLootTable(player): luck and the
            // opening entity are the only inputs that change the result.
            params.withLuck(player.getLuck())
                    .withOptionalParameter(LootContextParams.THIS_ENTITY, player);
        }
        LootParams lootParams = params.create(LootContextParamSets.CHEST);

        Container copy = new SimpleContainer(container.getContainerSize());
        table.fill(copy, lootParams, seed);

        List<LootItem> items = new ArrayList<>();
        for (int slot = 0; slot < copy.getContainerSize(); slot++) {
            ItemStack stack = copy.getItem(slot);
            if (!stack.isEmpty()) {
                items.add(new LootItem(slot, String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem())),
                        stack.getCount()));
            }
        }
        SeedSource source = new SeedSource(SeedSource.CONTAINER_LOOT_SEED, seed,
                DataScope.INTEGRATED_SERVER,
                I18n.s("toolkit.prediction.seed.location.container",
                        blockEntity.getClass().getSimpleName(), pos.toShortString()));
        List<String> verification = new ArrayList<>();
        verification.add(I18n.s("toolkit.prediction.verify.loot.table", key.identifier()));
        verification.add(I18n.s("toolkit.prediction.verify.loot.params",
                player == null ? I18n.s("toolkit.prediction.na") : Float.toString(player.getLuck())));
        verification.add(I18n.s("toolkit.prediction.verify.loot.copy", copy.getContainerSize()));
        return Prediction.loot(subject, key.identifier().toString(), source, items, verification);
    }
}
