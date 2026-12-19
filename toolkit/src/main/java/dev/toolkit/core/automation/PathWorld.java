package dev.toolkit.core.automation;

/**
 * The read-only world view the pathfinder needs. {@link TaskWorld} extends it,
 * so a task can plan against the live game or against the offline simulated
 * world without loading a Minecraft class.
 *
 * <p>Blocks are addressed by the block that contains the player's <b>feet</b>.
 * The body occupies {@code feet} and {@code feet.above()}; the block that
 * supports a standing position is {@code feet.below()}.
 */
public interface PathWorld {

    /** True when the block has a collision shape (a full block, slab, stair, ...). */
    boolean isSolid(BlockCoord pos);

    /**
     * Lava, fire, soul fire, cactus, magma, campfires, powder snow, ... Anything a
     * walking player must never enter or step onto. Default: nothing is damaging,
     * so a synthetic test world only has to override this when it cares.
     */
    default boolean isDamaging(BlockCoord pos) {
        return false;
    }

    /** Water (a swimmable fluid), as opposed to air. */
    default boolean isWater(BlockCoord pos) {
        return false;
    }

    /**
     * False for a position in an unloaded chunk. The search never expands an
     * unloaded node and fails with {@code TARGET_NOT_LOADED} when the target is
     * not loaded. Default: everything is loaded.
     */
    default boolean isLoaded(BlockCoord pos) {
        return true;
    }
}
