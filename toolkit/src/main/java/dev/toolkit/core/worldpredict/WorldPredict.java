package dev.toolkit.core.worldpredict;

import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.DataScope;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.WorldgenRandom;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The seed-derived world prediction model: a seed, the structures the game's own
 * placement logic says exist around the player, and the slime-chunk predicate for
 * a chunk.
 *
 * <p>This class is pure data and pure arithmetic. It does not touch the world, send
 * a packet, or generate a chunk. The two game calls it makes are the ones the game
 * itself uses:
 * <ul>
 *   <li>{@link WorldgenRandom#seedSlimeChunk(int, int, long, long)} - the exact
 *       helper {@code Slime.checkSlimeSpawnRules} calls (with the same literal
 *       salt) at {@code Slime.java:91};</li>
 *   <li>the records built by the caller from {@code StructurePlacement} and
 *       {@code Structure.findValidGenerationPoint} (no algorithm is reimplemented
 *       here).</li>
 * </ul>
 *
 * <p>Every row carries the {@link DataScope} it came from, and its badge is
 * {@link Badge#derive(DataScope)} - never hand-picked. On a remote server the seed
 * is not sent, so the model is {@link #remote(String)}: every row is
 * {@link DataScope#REMOTE_ONLY} and derives {@code NO DATA}.
 */
public final class WorldPredict {

    /** Below this the radius is too small to say anything useful. */
    public static final int MIN_RADIUS = 128;

    /** Above this the scan would be expensive without adding useful rows. */
    public static final int MAX_RADIUS = 2048;

    /** Default block radius around the player. */
    public static final int DEFAULT_RADIUS = 1024;

    /** The screen pages; more rows than this are dropped from the list. */
    public static final int MAX_STRUCTURE_ROWS = 40;

    /**
     * The salt literal in {@code Slime.checkSlimeSpawnRules}
     * ({@code WorldgenRandom.seedSlimeChunk(..., 987234911L)}). It is passed to the
     * game's own helper; the helper, not this constant, is the predicate.
     */
    public static final long SLIME_SALT = 987234911L;

    private static final String[] COMPASS =
            {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    // ------------------------------------------------------------------ pure math

    /** Clamp a requested block radius into the bounded, honest range. */
    public static int clampRadius(int requested) {
        if (requested <= 0) {
            return DEFAULT_RADIUS;
        }
        return Math.max(MIN_RADIUS, Math.min(MAX_RADIUS, requested));
    }

    /**
     * Eight-way compass direction from the player to a point, in the Minecraft
     * convention (north is -Z, east is +X). Pure math, displayed on every row.
     */
    public static String direction(double dx, double dz) {
        double angle = Math.toDegrees(Math.atan2(dx, -dz));
        int index = (int) Math.round(angle / 45.0) & 7;
        return COMPASS[index];
    }

    /**
     * The game's own slime-chunk predicate, called exactly as the game calls it:
     * {@code WorldgenRandom.seedSlimeChunk(chunkX, chunkZ, levelSeed, 987234911L)
     * .nextInt(10) == 0}.
     */
    public static boolean slimeChunk(int chunkX, int chunkZ, long seed) {
        return WorldgenRandom.seedSlimeChunk(chunkX, chunkZ, seed, SLIME_SALT).nextInt(10) == 0;
    }

    /** The published slime-chunk formula, used only by the offline test to prove the helper. */
    public static boolean slimeChunkMirror(int chunkX, int chunkZ, long seed, long salt) {
        long scrambled = seed
                + (long) (chunkX * chunkX * 4987142)
                + (long) (chunkX * 5947611)
                + (long) (chunkZ * chunkZ * 4392871L)
                + (long) (chunkZ * 389711)
                ^ salt;
        return new java.util.Random(scrambled).nextInt(10) == 0;
    }

    public static Comparator<StructurePrediction> byDistance() {
        return Comparator.comparingDouble(StructurePrediction::distance);
    }

    public static List<StructurePrediction> sorted(List<StructurePrediction> input) {
        List<StructurePrediction> copy = new ArrayList<>(input);
        copy.sort(byDistance());
        return copy;
    }

    // ------------------------------------------------------------------- records

    /**
     * Where the seed was read from and whether it exists on this client. The
     * {@link #scope} is the only input to the badge; the UI never chooses one.
     */
    public record SeedView(long value, DataScope scope, String source) {
        public SeedView {
            if (scope == null) {
                throw new IllegalArgumentException("a seed view must declare its scope");
            }
        }

        public boolean present() {
            return scope.present();
        }

        public Badge badge() {
            return Badge.derive(scope);
        }

        public String describe() {
            return present() ? value + " (0x" + Long.toHexString(value).toUpperCase() + ")" : "NO DATA";
        }

        public static SeedView absent(DataScope scope, String source) {
            return new SeedView(0L, scope, source);
        }
    }

    /**
     * One structure the game's placement data says exists. {@code locatePos} is
     * {@code StructurePlacement.getLocatePos(chunk)} - the same block the game's
     * own {@code /locate} returns; {@code generationPos} is the real generation
     * point from {@code Structure.findValidGenerationPoint}.
     */
    public record StructurePrediction(String structureId, String setId, ChunkPos chunk,
                                      BlockPos locatePos, BlockPos generationPos,
                                      double distance, String direction,
                                      DataScope scope, String method) {
        public StructurePrediction {
            if (scope == null) {
                throw new IllegalArgumentException("a structure row must declare its scope");
            }
        }

        public Badge badge() {
            return Badge.derive(scope);
        }
    }

    /** The slime-chunk readout for one chunk, with the exact helper that produced it. */
    public record SlimeChunk(int chunkX, int chunkZ, int blockX, int blockZ,
                             boolean slime, long seed, DataScope scope, String method) {
        public SlimeChunk {
            if (scope == null) {
                throw new IllegalArgumentException("a slime row must declare its scope");
            }
        }

        public Badge badge() {
            return Badge.derive(scope);
        }

        public String state() {
            return slime ? "SLIME CHUNK" : "not a slime chunk";
        }
    }

    /** A display row whose badge is derived from the scope it carries. */
    public record Row(String text, DataScope scope) {
        public Row {
            if (text == null || scope == null) {
                throw new IllegalArgumentException("a row needs text and a scope");
            }
        }

        public Badge badge() {
            return Badge.derive(scope);
        }
    }

    // --------------------------------------------------------------------- model

    private final String dimension;
    private final SeedView seed;
    private final List<StructurePrediction> structures;
    private final SlimeChunk slime;
    private final int radiusBlocks;
    private final int evaluatedCandidates;
    private final boolean truncated;
    private final long elapsedMillis;
    private final List<String> notes;

    private WorldPredict(String dimension, SeedView seed, List<StructurePrediction> structures,
                         SlimeChunk slime, int radiusBlocks, int evaluatedCandidates, boolean truncated,
                         long elapsedMillis, List<String> notes) {
        this.dimension = dimension;
        this.seed = seed;
        this.structures = List.copyOf(sorted(structures));
        this.slime = slime;
        this.radiusBlocks = radiusBlocks;
        this.evaluatedCandidates = evaluatedCandidates;
        this.truncated = truncated;
        this.elapsedMillis = elapsedMillis;
        this.notes = List.copyOf(notes);
    }

    public static WorldPredict of(String dimension, SeedView seed, List<StructurePrediction> structures,
                                  SlimeChunk slime, int radiusBlocks, int evaluatedCandidates,
                                  boolean truncated, long elapsedMillis, List<String> notes) {
        return new WorldPredict(dimension, seed, structures, slime, radiusBlocks,
                evaluatedCandidates, truncated, elapsedMillis, notes);
    }

    /** The seed is sent to nobody on a remote server; no sniffing is attempted. */
    public static WorldPredict remote(String dimension) {
        SeedView seed = SeedView.absent(DataScope.REMOTE_ONLY,
                "ServerLevel.getSeed(): not available, because a remote server does not send the world seed");
        return new WorldPredict(dimension, seed, List.of(), null, 0, 0, false, 0L,
                List.of("the remote server did not send a seed in this protocol version",
                        "structure and slime prediction need the seed, so no value is shown",
                        "no packet is sent and no seed is guessed or derived"));
    }

    /** No world loaded (or the prediction itself failed); the UI names what is missing. */
    public static WorldPredict unavailable(String dimension, DataScope scope, List<String> missing) {
        SeedView seed = SeedView.absent(scope, "no world seed readable right now");
        return new WorldPredict(dimension, seed, List.of(), null, 0, 0, false, 0L, missing);
    }

    public String dimension() {
        return dimension;
    }

    public SeedView seed() {
        return seed;
    }

    public List<StructurePrediction> structures() {
        return structures;
    }

    public SlimeChunk slime() {
        return slime;
    }

    public int radiusBlocks() {
        return radiusBlocks;
    }

    public int evaluatedCandidates() {
        return evaluatedCandidates;
    }

    public boolean truncated() {
        return truncated;
    }

    public long elapsedMillis() {
        return elapsedMillis;
    }

    public List<String> notes() {
        return notes;
    }

    public boolean exact() {
        return seed.present() && !structures.isEmpty();
    }

    /** The headline badge: the seed's scope decides it, not hand-picked. */
    public Badge badge() {
        return seed.badge();
    }

    public DataScope scope() {
        return seed.scope();
    }

    /** Fixed top-of-screen lines: seed, scope, radius, cost. */
    public List<String> headerLines() {
        List<String> out = new ArrayList<>();
        out.add("seed: " + this.seed.describe() + "  [" + this.seed.scope().label() + "]");
        out.add("dimension: " + this.dimension + "   radius: " + this.radiusBlocks
                + " blocks   candidates evaluated: " + this.evaluatedCandidates
                + (this.truncated ? " (capped)" : "")
                + "   " + this.elapsedMillis + " ms");
        if (this.seed.present()) {
            out.add("read from: " + this.seed.source());
        } else {
            out.add("why NO DATA: " + this.seed.scope().why());
        }
        return out;
    }

    /**
     * The body rows. Every row carries its own scope and its badge is derived from
     * it, so a present seed cannot produce a NO DATA row by accident and a missing
     * seed cannot produce an OK row.
     */
    public List<Row> rows() {
        List<Row> rows = new ArrayList<>();
        if (!this.seed.present()) {
            rows.add(new Row("seed unavailable: " + this.seed.scope().why(), this.seed.scope()));
            for (String note : this.notes) {
                rows.add(new Row(note, this.seed.scope()));
            }
            rows.add(new Row("structures: no list, because every structure position is derived from the seed",
                    this.seed.scope()));
            rows.add(new Row("slime chunks: no readout, because the predicate is derived from the seed",
                    this.seed.scope()));
            return rows;
        }

        if (this.slime != null) {
            rows.add(new Row(String.format(
                    "slime chunk (%d, %d) block (%d, %d): %s",
                    this.slime.chunkX(), this.slime.chunkZ(), this.slime.blockX(), this.slime.blockZ(),
                    this.slime.state()), this.slime.scope()));
        }
        for (StructurePrediction structure : this.structures) {
            rows.add(new Row(String.format(
                    "%s at (%d, %d)  dist=%.1f  dir=%s",
                    structure.structureId(),
                    structure.locatePos().getX(), structure.locatePos().getZ(),
                    structure.distance(), structure.direction()),
                    structure.scope()));
        }
        if (this.structures.isEmpty()) {
            rows.add(new Row("no structure placement found inside " + this.radiusBlocks
                    + " blocks for this dimension/seed", this.seed.scope()));
        }
        for (String note : this.notes) {
            rows.add(new Row(note, this.seed.scope()));
        }
        return rows;
    }

    /** Badge-prefixed body lines, for the paged screen and the proof log. */
    public List<String> lines() {
        List<String> out = new ArrayList<>();
        for (Row row : rows()) {
            out.add("[" + row.badge().compact() + "/" + row.scope().name() + "] " + row.text());
        }
        return out;
    }

    /** One line the screen prints to explain exactly what produced the rows. */
    public String confidenceLine() {
        if (!this.seed.present()) {
            return "unavailable: " + this.seed.scope().label() + " - " + this.seed.scope().why();
        }
        return "exact: " + this.structures.size() + " structure row(s) from the game's own StructurePlacement"
                + " + Structure.findValidGenerationPoint, slime predicate from WorldgenRandom.seedSlimeChunk,"
                + " seed read from " + this.seed.source();
    }
}
