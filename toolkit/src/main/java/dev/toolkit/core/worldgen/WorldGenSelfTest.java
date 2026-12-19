package dev.toolkit.core.worldgen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Offline gate for the parts of the local worldgen lane that are pure data:
 * ore classification and the replay cache (capacity, LRU order, hit/miss and
 * eviction accounting). The generator itself needs a live FML registry, so it
 * is proven in game, not here. The one structural claim that is checkable
 * offline - "the replay never asks the server for a chunk" - is a source scan.
 */
public final class WorldGenSelfTest {

    private static int checks;
    private static int failures;

    private WorldGenSelfTest() {}

    public static void main(String[] args) {
        testOreRules();
        testLruCache();
        testStageConstants();
        testNoServerChunkRead();
        System.out.println("[WorldGenSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void testOreRules() {
        for (String id : OreRules.EXAMPLES) {
            check("ore id classified: " + id, OreRules.isOreId(id));
        }
        check("ancient_debris is an ore", OreRules.isOreId("minecraft:ancient_debris"));
        check("stone is not an ore", !OreRules.isOreId("minecraft:stone"));
        check("deepslate is not an ore", !OreRules.isOreId("minecraft:deepslate"));
        check("raw iron block is not an ore", !OreRules.isOreId("minecraft:raw_iron_block"));
        check("iron block is not an ore", !OreRules.isOreId("minecraft:iron_block"));
        check("null is not an ore", !OreRules.isOreId(null));
        check("no-namespace id works", OreRules.isOreId("diamond_ore"));
        check("short name strips namespace", "diamond_ore".equals(OreRules.shortName("minecraft:diamond_ore")));
        check("all ore paths end in _ore or are ancient debris",
                OreRules.EXAMPLES.stream().allMatch(id -> {
                    String path = OreRules.shortName(id);
                    return path.equals("ancient_debris") || path.endsWith("_ore");
                }));
    }

    private static void testLruCache() {
        LruCache<String, Integer> cache = new LruCache<>(2);
        check("empty cache size", cache.size() == 0);
        check("empty cache miss", cache.get("a") == null);
        cache.put("a", 1);
        cache.put("b", 2);
        check("two entries fit", cache.size() == 2);
        check("hit a", cache.get("a") == 1);
        cache.put("c", 3);
        check("cache never exceeds capacity", cache.size() == 2);
        check("least recently used was evicted", cache.get("b") == null);
        check("recently used survived", cache.get("a") == 1);
        check("newest survived", cache.get("c") == 3);
        check("hit counter", cache.hits() == 3);
        check("miss counter", cache.misses() == 2);
        check("eviction counter", cache.evictions() == 1);
        LruCache<Integer, Integer> big = new LruCache<>(16);
        for (int i = 0; i < 100; i++) {
            big.put(i, i);
        }
        check("bounded after 100 puts", big.size() == 16);
        check("100 puts on a 16 cache evicted 84", big.evictions() == 84);
        check("only the newest 16 remain", big.get(99) == 99 && big.get(84) == 84 && big.get(83) == null);
    }

    private static void testStageConstants() {
        check("default feature radius is 1 (3x3)", ScratchGenerator.FEATURE_RADIUS == 1);
        check("terrain radius for the default is 2 (5x5)", ScratchGenerator.TERRAIN_RADIUS == 2);
        check("biome radius for the default is 3 (7x7)", ScratchGenerator.BIOME_RADIUS == 3);
        check("centre-only stage names FEATURES(1x1)",
                ScratchGenerator.stageDescription(0).contains("FEATURES(1x1)"));
        check("centre-only stage keeps the biome dependency at 5x5",
                ScratchGenerator.stageDescription(0).contains("BIOMES(5x5)")
                        && ScratchGenerator.stageDescription(0).contains("NOISE/SURFACE/CARVERS(3x3)"));
        check("default stage names FEATURES(3x3)",
                ScratchGenerator.stageDescription(1).contains("FEATURES(3x3)"));
        check("default stage names the 7x7 biome and 5x5 terrain rings",
                ScratchGenerator.stageDescription(1).contains("BIOMES(7x7)")
                        && ScratchGenerator.stageDescription(1).contains("NOISE/SURFACE/CARVERS(5x5)"));
        check("stage description is honest about the structure stage",
                ScratchGenerator.stageDescription(1).contains("STRUCTURE_STARTS")
                        && ScratchGenerator.stageDescription(1).contains("not replayed"));
        check("stage description names Blender=empty",
                ScratchGenerator.stageDescription(1).contains("Blender=empty"));
    }

    private static void testNoServerChunkRead() {
        Path source = Path.of("src/main/java/dev/toolkit/core/worldgen/ScratchGenerator.java");
        check("ScratchGenerator source is readable for the structural scan", Files.exists(source));
        if (!Files.exists(source)) {
            return;
        }
        try {
            String text = Files.readString(source, StandardCharsets.UTF_8);
            check("replay never calls ServerLevel.getChunk",
                    !text.contains("level.getChunk(") && !text.contains("level.getChunkSource().getChunk"));
            check("replay answers chunk reads from its scratch world",
                    text.contains("this.world.chunk("));
            check("scratch region overrides the chunk lookup",
                    text.contains("public ChunkAccess getChunk(int chunkX, int chunkZ)"));
            check("scratch region overrides the status-aware chunk lookup",
                    text.contains("public ChunkAccess getChunk(int chunkX, int chunkZ, ChunkStatus targetStatus,"
                            + " boolean loadOrGenerate)"));
        } catch (IOException failure) {
            check("ScratchGenerator source read: " + failure.getMessage(), false);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("[WorldGenSelfTest] FAIL " + name);
        }
    }
}
