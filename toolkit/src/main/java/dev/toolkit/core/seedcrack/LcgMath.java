package dev.toolkit.core.seedcrack;

/**
 * The 48-bit LCG and the placement mix of THIS host jar.
 *
 * <p>Everything here was read from
 * {@code minecraft-patched-26.2.0.88-sources.jar}, not assumed:
 * <ul>
 *   <li>{@code LegacyRandomSource.setSeed(long)} stores
 *       {@code (seed ^ 25214903917L) & ((1L << 48) - 1)};</li>
 *   <li>{@code LegacyRandomSource.next(int bits)} advances
 *       {@code state = state * 25214903917L + 11L} mod 2^48 and returns the top
 *       {@code bits};</li>
 *   <li>{@code BitRandomSource.nextInt(int bound)} is
 *       {@code next(31) % bound} (the rejection guard is dead for a 31-bit
 *       non-negative sample);</li>
 *   <li>{@code WorldgenRandom.setLargeFeatureWithSalt(seed, x, z, salt)} is
 *       {@code seed + x * 341873128712L + z * 132897987541L + salt} - it is
 *       <b>linear in the seed</b>. The {@code seed * seed * 9327144L} term the
 *       task brief expected does <b>not</b> exist in this jar; the mix inversion
 *       is therefore a subtraction, not a modular square root.</li>
 * </ul>
 *
 * <p>Because the state is masked to 48 bits, a structure position only depends
 * on the world seed modulo 2^48. The top 16 bits of a 64-bit world seed are
 * invisible to this route; a recovered seed is a residue class.
 */
public final class LcgMath {

    public static final long MULTIPLIER = 25214903917L;
    public static final long INCREMENT = 11L;
    public static final long MASK = (1L << 48) - 1;
    /** {@code WorldgenRandom.setLargeFeatureWithSalt} x coefficient. */
    public static final long X_COEFF = 341873128712L;
    /** {@code WorldgenRandom.setLargeFeatureWithSalt} z coefficient. */
    public static final long Z_COEFF = 132897987541L;
    /** {@code MULTIPLIER}-inverse modulo 2^48, used to walk the LCG backwards. */
    public static final long MULTIPLIER_INV = inverseOdd(MULTIPLIER, 48);

    private LcgMath() {}

    /** Multiplicative inverse of an odd long modulo 2^{bits}. */
    public static long inverseOdd(long a, int bits) {
        long x = a; // Newton iteration: x <- x * (2 - a*x) mod 2^bits
        x *= 2 - a * x;
        x *= 2 - a * x;
        x *= 2 - a * x;
        x *= 2 - a * x;
        x *= 2 - a * x;
        x *= 2 - a * x;
        return x & ((1L << bits) - 1);
    }

    /** The LCG state the game installs for a combined mix value. */
    public static long initialState(long combined) {
        return (combined ^ MULTIPLIER) & MASK;
    }

    /** {@code combined} of {@code setLargeFeatureWithSalt}, reduced mod 2^48. */
    public static long combined(long seed, int gridX, int gridZ, int salt) {
        return (seed + (long) gridX * X_COEFF + (long) gridZ * Z_COEFF + salt) & MASK;
    }

    /** One {@code next(31)} step: returns {@code newState}, value is {@code newState >>> 17}. */
    public static long advance(long state) {
        return (state * MULTIPLIER + INCREMENT) & MASK;
    }

    /** {@code next(31)} as a 31-bit int. */
    public static int next31(long state) {
        return (int) (advance(state) >>> 17);
    }

    /** {@code nextInt(bound)}: mirrors {@code BitRandomSource.nextInt}, including its power-of-two path. */
    public static int nextInt(long state, int bound) {
        int sample = next31(state);
        if ((bound & (bound - 1)) == 0) {
            // The game's power-of-two branch: (bound * sample) >> 31.
            return (int) ((long) bound * sample >> 31);
        }
        return sample % bound;
    }

    /** Number of {@code next(31)} values the placement AP covers for {@code q1 = r1 + n*a < 2^31}. */
    public static long drawCount(int window, int r1) {
        return ((1L << 31) - 1L - r1) / window + 1L;
    }

    /** Number of trailing zero bits; {@code v2(n)} for n > 0. */
    public static int v2(int n) {
        return Integer.numberOfTrailingZeros(n);
    }

    /** The seed residue implied by a first output state and a structure constant. */
    public static long seedFromFirstState(long firstState, long combinedConstant) {
        long x0 = ((firstState - INCREMENT) & MASK) * MULTIPLIER_INV & MASK;
        return (((x0 ^ MULTIPLIER) & MASK) - combinedConstant) & MASK;
    }

    /**
     * The two spreads the game's placement RNG produces for one sector and one
     * seed residue. {@code spreadType == 0} is LINEAR, {@code 1} is TRIANGULAR.
     * Returns {@code {spreadX, spreadZ}}.
     */
    public static int[] spreads(long seedResidue, int spacing, int separation, int salt,
                                int spreadType, int gridX, int gridZ) {
        int limit = spacing - separation;
        long state = initialState(combined(seedResidue, gridX, gridZ, salt));
        int x;
        int z;
        if (spreadType == 1) {
            int a = nextInt(state, limit);
            state = advance(state);
            int b = nextInt(state, limit);
            state = advance(state);
            x = (a + b) / 2;
            int c = nextInt(state, limit);
            state = advance(state);
            int d = nextInt(state, limit);
            z = (c + d) / 2;
        } else {
            x = nextInt(state, limit);
            state = advance(state);
            z = nextInt(state, limit);
        }
        return new int[]{x, z};
    }

    /** The placement chunk of the sector containing {@code (sourceChunkX, sourceChunkZ)}. */
    public static long mirrorPlacement(long seedResidue, StructurePlacementSpec spec,
                                       int sourceChunkX, int sourceChunkZ) {
        int gx = Math.floorDiv(sourceChunkX, spec.spacing());
        int gz = Math.floorDiv(sourceChunkZ, spec.spacing());
        int[] s = spreads(seedResidue, spec.spacing(), spec.separation(), spec.salt(),
                spec.spreadType(), gx, gz);
        return pack(gx * spec.spacing() + s[0], gz * spec.spacing() + s[1]);
    }

    public static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    public static int unpackX(long packed) {
        return (int) (packed >> 32);
    }

    public static int unpackZ(long packed) {
        return (int) packed;
    }
}
