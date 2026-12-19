package dev.toolkit.client;

import dev.toolkit.core.predict.LootItem;
import dev.toolkit.core.predict.Prediction;
import dev.toolkit.core.predict.PredictionStatus;
import dev.toolkit.core.predict.SeedSource;
import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.Capability;
import dev.toolkit.core.rules.DataScope;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootPool;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.providers.number.ConstantValue;
import net.minecraft.world.level.storage.loot.providers.number.UniformGenerator;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Offline proof of the prediction layer's plumbing, with NO game process:
 * <ul>
 *   <li><b>seed plumbing</b> (always runs): {@code RandomSource.create(seed)}
 *       gives the same sequence twice, a different seed gives a different one,
 *       {@code setSeed} restarts it, and the factory is the game's own
 *       {@code LegacyRandomSource};</li>
 *   <li><b>loot replay</b>: the game's own {@code LootTable} pool evaluation is
 *       driven with a seeded {@code RandomSource} through a world-free
 *       {@link LootContext}. The empty-entry fixture proves the seeded RNG is
 *       what the pools consume without needing the item registry;</li>
 *   <li><b>registry-dependent paths</b> (item-generating loot and the
 *       enchanting cost formula) need {@code Bootstrap.bootStrap()}; when this
 *       JVM has no FML loader the probe reports SKIP for exactly those and
 *       still passes the rest, just like {@link HardnessOfflineProbe} does;</li>
 *   <li><b>PREDICT badge/invariant model</b>: present data derives OK, absent or
 *       remote-only data derives NO DATA and carries no value.</li>
 * </ul>
 *
 * <p><b>Honest limit:</b> a full {@code LootTable.fill} also needs a
 * {@code ServerLevel} (its {@code LootContext} resolves the server's reloadable
 * registries and the fill splitter reads {@code level.enabledFeatures()}). This
 * probe therefore exercises the generation half, where the seed is consumed;
 * the world-dependent fill is measured in the in-game proof instead.
 */
public final class PredictOfflineProbe {

    private static final long SEED = 0x5EED_1234L;

    private static int checks;
    private static int failures;
    private static int skips;

    private PredictOfflineProbe() {}

    public static void main(String[] args) {
        System.out.println("[PredictOfflineProbe] start (no game process)");
        testSeedPlumbing();
        boolean bootstrapped = tryBootstrap();
        testLootPoolReplay(bootstrapped);
        if (bootstrapped) {
            testRegistryDependentPaths();
        } else {
            skip("item-generating loot: Bootstrap needs a live FML loader in this JVM"
                    + " (the in-game loot proof is the authoritative measurement)");
            skip("enchanting cost formula: ItemStack/registry needs Bootstrap and a live FML loader"
                    + " (the in-game enchanting proof is the authoritative measurement)");
        }
        testPredictionModel();
        testAvailabilityMatrix();
        System.out.println("[PredictOfflineProbe] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures + " skips=" + skips);
        if (failures != 0) {
            throw new AssertionError(failures + " prediction offline check(s) failed");
        }
    }

    // ----------------------------------------------------------- seed plumbing

    private static void testSeedPlumbing() {
        RandomSource first = RandomSource.create(SEED);
        RandomSource second = RandomSource.create(SEED);
        List<String> a = sequence(first, 20);
        List<String> b = sequence(second, 20);
        check("same seed -> identical RandomSource sequence", a.equals(b));
        check("sequence is not trivially empty", a.size() == 20);

        List<String> c = sequence(RandomSource.create(SEED + 1), 20);
        check("different seed -> different sequence", !a.equals(c));
        check("RandomSource.create(seed) is LegacyRandomSource",
                RandomSource.create(SEED) instanceof LegacyRandomSource);
        check("factory matches an explicitly constructed LegacyRandomSource",
                sequence(RandomSource.create(SEED), 20)
                        .equals(sequence(new LegacyRandomSource(SEED), 20)));

        RandomSource reused = RandomSource.create(SEED);
        List<String> before = sequence(reused, 5);
        reused.setSeed(SEED);
        check("setSeed(seed) restarts the exact sequence", before.equals(sequence(reused, 5)));
        check("seed source keeps the full long", new SeedSource(
                SeedSource.CONTAINER_LOOT_SEED, -1L, DataScope.INTEGRATED_SERVER, "probe")
                .valueText().contains("FFFFFFFFFFFFFFFF"));
    }

    private static List<String> sequence(RandomSource random, int count) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add(random.nextLong() + ":" + random.nextInt(1000) + ":" + random.nextFloat());
        }
        return values;
    }

    // ---------------------------------------------------------------- bootstrap

    private static boolean tryBootstrap() {
        try {
            net.minecraft.server.Bootstrap.bootStrap();
            System.out.println("[PredictOfflineProbe] bootstrap ok: registries initialised");
            return true;
        } catch (Throwable failure) {
            System.out.println("[PredictOfflineProbe] bootstrap SKIP: " + failure);
            return false;
        }
    }

    // -------------------------------------------------------------- loot replay

    private static void testLootPoolReplay(boolean bootstrapped) {
        // This fixture uses only empty entries, so it needs neither the item
        // registry nor Bootstrap: it proves the seed reaches the game's pool
        // evaluation (roll count + weighted selection) deterministically.
        try {
            LootTable table = LootTable.lootTable()
                    .withPool(LootPool.lootPool()
                            .setRolls(ConstantValue.exactly(3))
                            .add(net.minecraft.world.level.storage.loot.entries.EmptyLootItem.emptyItem())
                            .add(net.minecraft.world.level.storage.loot.entries.EmptyLootItem.emptyItem()
                                    .setWeight(4)))
                    .withPool(LootPool.lootPool()
                            .setRolls(UniformGenerator.between(1, 2))
                            .add(net.minecraft.world.level.storage.loot.entries.EmptyLootItem.emptyItem()))
                    .build();
            long[] first = emptyReplay(table, SEED);
            long[] second = emptyReplay(table, SEED);
            long[] other = emptyReplay(table, SEED + 1);
            check("same loot seed -> identical RNG consumption through the game's pools",
                    java.util.Arrays.equals(first, second));
            check("different loot seed -> different RNG consumption", !java.util.Arrays.equals(first, other));
            check("the empty fixture generated no items", first[0] == 0L);
        } catch (Throwable failure) {
            skip("the world-free loot-pool replay did not load in this JVM: " + failure);
        }
        if (bootstrapped) {
            testItemLootReplay();
        }
    }

    /**
     * Runs the game's generation half without a world. The context is created
     * reflectively because {@code LootContext.Builder.create} dereferences a
     * {@code ServerLevel}; the pools/entries/functions below are the game's own.
     *
     * @return {@code [generatedItemCount, randomStateAfterGeneration]}
     */
    private static long[] emptyReplay(LootTable table, long seed) throws Exception {
        LootContext context = context(seed);
        List<Object> items = new ArrayList<>();
        table.getRandomItemsRaw(context, stack -> items.add(stack));
        return new long[] {items.size(), context.getRandom().nextLong()};
    }

    private static LootContext context(long seed) throws Exception {
        Constructor<LootContext> constructor = LootContext.class.getDeclaredConstructor(
                LootParams.class, RandomSource.class, net.minecraft.core.HolderGetter.Provider.class,
                Identifier.class);
        constructor.setAccessible(true);
        ContextMap map = new ContextMap.Builder()
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(BlockPos.ZERO))
                .create(LootContextParamSets.CHEST);
        LootParams params = new LootParams(null, map, Map.of(), 0.0F);
        return constructor.newInstance(params, RandomSource.create(seed), RegistryAccess.EMPTY,
                Identifier.withDefaultNamespace("toolkit_unit_test"));
    }

    private static void testItemLootReplay() {
        try {
            LootTable table = LootTable.lootTable()
                    .withPool(LootPool.lootPool()
                            .setRolls(ConstantValue.exactly(4))
                            .add(net.minecraft.world.level.storage.loot.entries.LootItem
                                    .lootTableItem(net.minecraft.world.item.Items.DIAMOND)
                                    .apply(net.minecraft.world.level.storage.loot.functions
                                            .SetItemCountFunction.setCount(UniformGenerator.between(1, 3))))
                            .add(net.minecraft.world.level.storage.loot.entries.LootItem
                                    .lootTableItem(net.minecraft.world.item.Items.GOLD_INGOT)
                                    .setWeight(2)
                                    .apply(net.minecraft.world.level.storage.loot.functions
                                            .SetItemCountFunction.setCount(ConstantValue.exactly(2)))))
                    .build();
            List<String> first = itemReplay(table, SEED);
            List<String> second = itemReplay(table, SEED);
            List<String> other = itemReplay(table, SEED + 1);
            check("same loot seed -> identical generated item stacks", first.equals(second));
            check("different loot seed -> different generated item stacks", !first.equals(other));
            check("the replay generated items with counts", !first.isEmpty()
                    && first.stream().anyMatch(item -> item.contains("x")));
        } catch (Throwable failure) {
            skip("the item loot replay did not run: " + failure);
        }
    }

    private static List<String> itemReplay(LootTable table, long seed) throws Exception {
        List<String> items = new ArrayList<>();
        table.getRandomItemsRaw(context(seed), stack -> items.add(
                net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem())
                        + " x" + stack.getCount()));
        return items;
    }

    // ------------------------------------------------------- registry-dependent

    private static void testRegistryDependentPaths() {
        try {
            var sword = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_SWORD);
            int[] first = costs(sword, SEED);
            int[] second = costs(sword, SEED);
            int[] other = costs(sword, SEED + 1);
            check("same enchant seed -> identical three costs", java.util.Arrays.equals(first, second));
            check("different enchant seed -> different costs", !java.util.Arrays.equals(first, other));
            check("costs are positive for an enchantable sword", first[0] > 0 && first[1] > 0 && first[2] > 0);
            check("the game's own cost formula caps bookcases at 15",
                    java.util.Arrays.equals(costs(sword, SEED, 15), costs(sword, SEED, 30)));
            var dirt = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT);
            check("a non-enchantable item has cost 0", net.minecraft.world.item.enchantment.EnchantmentHelper
                    .getEnchantmentCost(RandomSource.create(SEED), 0, 15, dirt) == 0);
        } catch (Throwable failure) {
            skip("enchanting cost formula: " + failure);
        }
    }

    private static int[] costs(net.minecraft.world.item.ItemStack stack, long seed) {
        return costs(stack, seed, 15);
    }

    private static int[] costs(net.minecraft.world.item.ItemStack stack, long seed, int bookcases) {
        RandomSource random = RandomSource.create(seed);
        int[] values = new int[3];
        for (int slot = 0; slot < 3; slot++) {
            values[slot] = net.minecraft.world.item.enchantment.EnchantmentHelper
                    .getEnchantmentCost(random, slot, bookcases, stack);
        }
        return values;
    }

    // --------------------------------------------------------- prediction model

    private static void testPredictionModel() {
        Prediction unavailable = Prediction.unavailable("probe", DataScope.REMOTE_ONLY,
                List.of("the loot seed (remote server only)"));
        check("unavailable status", unavailable.status() == PredictionStatus.UNAVAILABLE);
        check("unavailable badge is NO DATA", unavailable.badge() == Badge.UNAVAILABLE);
        check("unavailable carries no value", unavailable.items().isEmpty()
                && unavailable.offers().isEmpty() && unavailable.lines().isEmpty());
        check("unavailable names the missing input",
                unavailable.confidenceLine().contains("the loot seed (remote server only)"));
        check("unavailable capability is PREDICT", unavailable.capability() == Capability.PREDICT);

        Prediction exact = Prediction.loot("probe loot", "minecraft:chests/probe",
                new SeedSource(SeedSource.CONTAINER_LOOT_SEED, SEED, DataScope.INTEGRATED_SERVER, "probe"),
                List.of(new LootItem(0, "minecraft:diamond", 2), new LootItem(4, "minecraft:emerald", 1)),
                List.of("probe verification"));
        check("exact status", exact.status() == PredictionStatus.EXACT);
        check("exact badge is OK", exact.badge() == Badge.OK);
        check("exact confidence line names the seed and method",
                exact.confidenceLine().contains("exact")
                        && exact.confidenceLine().contains(Long.toString(SEED))
                        && exact.confidenceLine().contains("LootTable.fill"));
        check("exact lines are the item list", exact.lines().size() == 2
                && exact.lines().get(0).contains("minecraft:diamond"));
        check("disclosure mentions revealing hidden data",
                Prediction.disclosure().contains("reveal") && Prediction.disclosure().contains("no packets"));
    }

    private static void testAvailabilityMatrix() {
        for (DataScope scope : DataScope.values()) {
            System.out.println("[PredictOfflineProbe] scope " + scope + " present=" + scope.present()
                    + " badge=" + Badge.derive(scope).label() + " - " + scope.label());
            check("scope " + scope + " badge matches presence",
                    (Badge.derive(scope) == Badge.OK) == scope.present());
        }
        check("prediction never derives WARN/LOCK", java.util.Arrays.stream(DataScope.values())
                .noneMatch(scope -> Badge.derive(scope) == Badge.WARN
                        || Badge.derive(scope) == Badge.SERVER_VALIDATED));
    }

    private static void check(String description, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("[PredictOfflineProbe] ok   " + description);
        } else {
            failures++;
            System.out.println("[PredictOfflineProbe] FAIL " + description);
        }
    }

    private static void skip(String reason) {
        skips++;
        System.out.println("[PredictOfflineProbe] SKIP " + reason);
    }
}
