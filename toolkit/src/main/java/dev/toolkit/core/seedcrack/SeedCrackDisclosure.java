package dev.toolkit.core.seedcrack;

/**
 * The exact sentences a UI must show for this feature. Kept in core so the
 * wording cannot drift between a screen, a log line and the documentation.
 *
 * <p>The honesty boundary is the point: recovery is math on data the client
 * received, under the premise that the client's generation matches the world's.
 * It is never "the seed is X" unless the game's own code reproduced every
 * observation, and a failure never asserts that the world is vanilla.
 */
public final class SeedCrackDisclosure {

    private SeedCrackDisclosure() {}

    /** Shown before a run: what the result means and what it does not. */
    public static final String PREMISE =
            "Recovery assumes this client's world generation matches the world's: the same structure-set"
                    + " registry and the same placement code. It sends no packet, asks the server nothing and"
                    + " reads no save file; it is arithmetic on structure positions and biomes the client has"
                    + " already received.";

    /** Shown when a candidate set is non-empty. */
    public static final String CANDIDATES =
            "A candidate set, not a guess: every listed seed residue is one that reproduced all recorded"
                    + " observations under this client's generation. A larger set means the observations carry"
                    + " too few bits; add structures or biomes to narrow it.";

    /** Shown when nothing verifies. Never says the world is vanilla or that the seed is unavailable. */
    public static final String NO_CANDIDATE =
            "No candidate reproduced the observations. The world may use generation this client does not"
                    + " have (a server-side datapack, plugin or different mod set), or an observation is wrong"
                    + " (player-built blocks mistaken for a structure). This does not prove the world is"
                    + " vanilla, and no seed is asserted.";

    /** The anti-xray point, stated as an advantage of the route, not as a bypass. */
    public static final String ANTI_XRAY =
            "Anti-xray replaces block ids in received chunks; it does not alter biomes, structure existence"
                    + " or the placement mathematics. This route therefore does not depend on seeing the real"
                    + " blocks - but it does not defeat or evade any protection, and it sends nothing.";

    /** The bit boundary: what structure placement can and cannot see. */
    public static final String HIGH_BITS =
            "Structure placement masks the LCG state to 48 bits, so the top 16 bits of a 64-bit world seed"
                    + " are invisible to this route: recovery yields a residue class modulo 2^48. Biome or"
                    + " terrain observations from a loaded generator are what can pin the high bits.";

    /** What the observations must be. */
    public static final String NEEDS_OBSERVATIONS =
            "Needs already-explored observations: structure positions the client holds (a structure start,"
                    + " the server's own /locate answer, or generation-determined block evidence), plus biomes"
                    + " from loaded chunks or slime-chunk observations. More constraints, smaller candidate set.";
}
