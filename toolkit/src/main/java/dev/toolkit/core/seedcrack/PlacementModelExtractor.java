package dev.toolkit.core.seedcrack;

import dev.toolkit.core.ReflectAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the placement model out of the generator the CLIENT loaded.
 *
 * <p>This is the part that makes recovery general rather than vanilla-only. A
 * modded world is attackable exactly when the client has the same generator: the
 * structure-set registry is synced, so the placement objects - and their spacing,
 * separation, salt and spread type - are present locally. The extractor reads
 * those numbers off the objects (never a hardcoded vanilla table), classifies
 * each placement by whether the same 48-bit LCG mathematics still holds, and
 * reports what an override actually calls using the class's constant pool.
 *
 * <p>For an override the deciding check is numerical, not a guess: the loaded
 * object's {@code getPotentialStructureChunk} is compared with the mirror on a
 * fixed probe set. If it agrees, inversion is a parameter variant and is allowed;
 * if it disagrees, the placement is {@code NOT_INVERTIBLE} and only verification
 * (which runs the loaded object itself) is offered.
 */
public final class PlacementModelExtractor {

    private static final long[] PROBE_SEEDS = {
            0L, 1L, 20261006L, 0x5EED1234L, 0x0123456789ABL, -1L, -987654321L,
            0x1234_5678_9ABC_DEF0L, 0xDEAD_BEEF_CAFE_BABEL, 42L
    };
    private static final int[][] PROBE_SECTORS = {
            {0, 0}, {3, -2}, {-5, 7}, {11, 13}, {-1, -1}, {8, 4}
    };

    private PlacementModelExtractor() {}

    /** All structure sets the generator can place in this dimension, classified. */
    public static List<PlacementModel> extract(ChunkGeneratorStructureState state) {
        return extractSets(state.possibleStructureSets());
    }

    /**
     * The CLIENT's own loaded structure-set registry. On a remote server this is
     * the registry built from the client's datapacks and mods - which is exactly
     * the generation function the premise says must match the world's.
     */
    public static List<PlacementModel> extract(RegistryAccess access) {
        return extract(access.lookupOrThrow(Registries.STRUCTURE_SET));
    }

    public static List<PlacementModel> extract(Registry<StructureSet> structureSets) {
        List<PlacementModel> models = new ArrayList<>();
        for (Map.Entry<ResourceKey<StructureSet>, StructureSet> entry : structureSets.entrySet()) {
            models.add(classify(entry.getKey().identifier().toString(),
                    entry.getValue().placement()));
        }
        return models;
    }

    public static List<PlacementModel> extractSets(List<Holder<StructureSet>> sets) {
        List<PlacementModel> models = new ArrayList<>(sets.size());
        int index = 0;
        for (Holder<StructureSet> holder : sets) {
            String id = holder.unwrapKey().map(key -> key.identifier().toString())
                    .orElse("structure_set#" + index);
            models.add(classify(id, holder.value().placement()));
            index++;
        }
        return models;
    }

    /** Classify one live placement object. */
    public static PlacementModel classify(String setId, StructurePlacement placement) {
        String className = placement.getClass().getName();
        List<String> refs = constantPoolMethodReferences(placement.getClass());
        boolean overrides = overridesComputation(placement.getClass());
        boolean differentRandomSource = refs.stream().anyMatch(ref ->
                ref.contains("Xoroshiro") || ref.contains("fromHashOf") || ref.contains("hashCode")
                        || ref.contains("Mth.getSeed") || ref.contains("RandomSource.create"));

        if (!(placement instanceof RandomSpreadStructurePlacement spread)) {
            return new PlacementModel(setId, className, PlacementModel.Classification.NOT_INVERTIBLE,
                    null, overrides, false, 0,
                    "not a RandomSpreadStructurePlacement (" + placement.type().toString()
                            + "); offsets are not the 48-bit LCG draw this inverter solves",
                    refs);
        }

        Integer salt = readSalt(placement);
        if (salt == null) {
            return new PlacementModel(setId, className, PlacementModel.Classification.NOT_INVERTIBLE,
                    null, overrides, false, 0,
                    "spacing/separation/spread type are readable but the salt field could not be read",
                    refs);
        }
        StructurePlacementSpec spec;
        try {
            spec = new StructurePlacementSpec(setId, spread.spacing(), spread.separation(), salt,
                    spread.spreadType() == net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType.TRIANGULAR
                            ? StructurePlacementSpec.TRIANGULAR : StructurePlacementSpec.LINEAR,
                    "loaded registry: " + className);
        } catch (RuntimeException e) {
            return new PlacementModel(setId, className, PlacementModel.Classification.NOT_INVERTIBLE,
                    null, overrides, false, 0, "invalid placement parameters: " + e.getMessage(), refs);
        }

        if (!overrides) {
            return new PlacementModel(setId, className,
                    PlacementModel.Classification.INVERTIBLE_VANILLA_MATH, spec, false, true,
                    0, "inherits getPotentialStructureChunk; spacing=" + spread.spacing()
                    + " separation=" + spread.separation() + " salt=" + salt
                    + " spread=" + spread.spreadType(), refs);
        }

        // An override: decide by running it, not by trusting a marker string.
        int probes = 0;
        int mismatches = 0;
        String firstMismatch = null;
        for (long seed : PROBE_SEEDS) {
            for (int[] sector : PROBE_SECTORS) {
                int chunkX = sector[0] * spread.spacing();
                int chunkZ = sector[1] * spread.spacing();
                var actual = spread.getPotentialStructureChunk(seed, chunkX, chunkZ);
                long mirror = LcgMath.mirrorPlacement(seed, spec, chunkX, chunkZ);
                probes++;
                if (actual.x() != LcgMath.unpackX(mirror) || actual.z() != LcgMath.unpackZ(mirror)) {
                    mismatches++;
                    if (firstMismatch == null) {
                        firstMismatch = "seed=" + seed + " sector=(" + sector[0] + "," + sector[1]
                                + ") override=(" + actual.x() + "," + actual.z()
                                + ") mirror=(" + LcgMath.unpackX(mirror) + "," + LcgMath.unpackZ(mirror) + ")";
                    }
                }
            }
        }
        if (mismatches == 0 && !differentRandomSource) {
            return new PlacementModel(setId, className,
                    PlacementModel.Classification.INVERTIBLE_OVERRIDE, spec, true, true, probes,
                    "override reproduces the 48-bit LCG placement on all " + probes
                            + " probes; bytecode references: " + joinRefs(refs), refs);
        }
        return new PlacementModel(setId, className,
                PlacementModel.Classification.NOT_INVERTIBLE, spec, true, false, probes,
                (mismatches > 0 ? "override diverges from the LCG placement (" + mismatches + "/" + probes
                        + " probes; first " + firstMismatch + ")"
                        : "override references a different random source")
                        + "; bytecode references: " + joinRefs(refs),
                refs);
    }

    /** Live placements by set id, for verification-only use. */
    public static Map<String, StructurePlacement> livePlacements(ChunkGeneratorStructureState state) {
        Map<String, StructurePlacement> map = new LinkedHashMap<>();
        int index = 0;
        for (Holder<StructureSet> holder : state.possibleStructureSets()) {
            String id = holder.unwrapKey().map(key -> key.identifier().toString())
                    .orElse("structure_set#" + index);
            map.put(id, holder.value().placement());
            index++;
        }
        return map;
    }

    // ---------------------------------------------------------- object fields

    private static Integer readSalt(StructurePlacement placement) {
        try {
            Field field = ReflectAccess.findField(placement.getClass(), "salt");
            if (field == null) {
                return null;
            }
            Object value = ReflectAccess.read(placement, field);
            return value instanceof Integer integer ? integer : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** True when any class between the concrete class and RandomSpread overrides the computation. */
    private static boolean overridesComputation(Class<?> type) {
        Class<?> cursor = type;
        while (cursor != null && cursor != RandomSpreadStructurePlacement.class
                && cursor != StructurePlacement.class) {
            for (Method method : cursor.getDeclaredMethods()) {
                String name = method.getName();
                if (name.equals("getPotentialStructureChunk") || name.equals("isPlacementChunk")
                        || name.equals("isStructureChunk")) {
                    return true;
                }
            }
            cursor = cursor.getSuperclass();
        }
        return false;
    }

    // ----------------------------------------------------------- bytecode read

    /**
     * The method references in a class's constant pool. This is a read-only
     * inspection of the loaded class's own class file; it names what an override
     * calls (for example {@code WorldgenRandom.setLargeFeatureWithSalt}) so the
     * report can state the variant instead of guessing.
     */
    static List<String> constantPoolMethodReferences(Class<?> type) {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            if (in == null) {
                return List.of();
            }
            return readConstantPool(new DataInputStream(in));
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    private static List<String> readConstantPool(DataInputStream in) throws IOException {
        if (in.readInt() != 0xCAFEBABE) {
            return List.of();
        }
        in.readUnsignedShort();
        in.readUnsignedShort();
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        int[] classNameIndex = new int[count];
        int[] nameAndTypeName = new int[count];
        int[] methodRefClass = new int[count];
        int[] methodRefNameAndType = new int[count];
        boolean[] isMethodRef = new boolean[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> {
                    int length = in.readUnsignedShort();
                    byte[] bytes = new byte[length];
                    in.readFully(bytes);
                    utf8[i] = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                }
                case 7 -> classNameIndex[i] = in.readUnsignedShort();
                case 9, 10, 11 -> {
                    methodRefClass[i] = in.readUnsignedShort();
                    methodRefNameAndType[i] = in.readUnsignedShort();
                    isMethodRef[i] = tag == 10;
                }
                case 12 -> {
                    nameAndTypeName[i] = in.readUnsignedShort();
                    in.readUnsignedShort();
                }
                case 8, 16, 19, 20 -> in.skipBytes(2);
                case 15 -> in.skipBytes(3);
                case 3, 4 -> in.skipBytes(4);
                case 5, 6 -> {
                    in.skipBytes(8);
                    i++;
                }
                case 17, 18 -> in.skipBytes(4);
                default -> throw new IOException("unknown constant pool tag " + tag);
            }
        }
        List<String> refs = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            if (!isMethodRef[i]) {
                continue;
            }
            String owner = utf8[classNameIndex[methodRefClass[i]]];
            String name = utf8[nameAndTypeName[methodRefNameAndType[i]]];
            if (owner != null && name != null) {
                refs.add(owner.replace('/', '.') + "." + name);
            }
            if (refs.size() >= 512) {
                break;
            }
        }
        return refs;
    }

    private static String joinRefs(List<String> refs) {
        if (refs.isEmpty()) {
            return "(bytecode unavailable)";
        }
        // Only the random-source relevant references are reported; the full pool is noisy.
        List<String> filtered = new ArrayList<>();
        for (String ref : refs) {
            if (ref.contains("Random") || ref.contains("setLargeFeature") || ref.contains("nextInt")
                    || ref.contains("hashCode") || ref.contains("getSeed")
                    || ref.contains("getPotentialStructureChunk")) {
                filtered.add(ref);
            }
        }
        if (filtered.isEmpty()) {
            filtered = refs.subList(0, Math.min(8, refs.size()));
        }
        return String.join(", ", filtered.subList(0, Math.min(12, filtered.size())));
    }
}
