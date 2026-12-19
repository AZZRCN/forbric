package dev.toolkit.core.automation;

import java.util.Set;

/**
 * Everything a task is allowed to do to the live game. The client implements
 * this with the real player/world; the offline self-test implements it with a
 * simulated flat world.
 *
 * <p>Deliberately narrow: tasks cannot write blocks directly or teleport. They
 * can only query the world, aim, choose a hotbar tool, use the normal destroy
 * path, and ask for movement input. That is the "client-side input generation"
 * boundary the product promises.
 */
public interface TaskWorld extends PathWorld {

    /** Monotonic client tick counter. The caller advances it once per game tick. */
    long tick();

    Vec3 position();

    boolean onGround();

    /** Any screen (inventory, container, chat, pause) is open. */
    boolean screenOpen();

    boolean dead();

    /** The shared rules kill switch. */
    boolean killSwitch();

    /** True once if the player's health dropped since the previous call. */
    boolean damagedSinceLastPoll();

    /** A physical movement/attack key or mouse button is held by the player. */
    boolean playerInputActive();

    /** Identity of the current dimension, used to stop an active task on a transfer. */
    String dimension();

    boolean isAir(BlockCoord pos);

    // isSolid / isDamaging / isWater / isLoaded are inherited from PathWorld: the
    // pathfinder and the task engine share exactly one definition of "walkable".

    /** Registry id such as {@code minecraft:diamond_ore}, or "" for unloaded. */
    String blockId(BlockCoord pos);

    /** Nearest matching non-air block within {@code radius} of {@code center}, or null. */
    BlockCoord nearestMatch(BlockCoord center, int radius, BlockFilter filter, Set<BlockCoord> excluded);

    double reach();

    void lookAt(Vec3 target);

    /** Selects the best hotbar tool for the block (hotbar only, like the rules layer). */
    void selectBestTool(BlockCoord pos);

    /**
     * Normal block destruction. {@code start=true} begins a new break, false
     * continues the current one. COMPLETE means the block is now air.
     */
    BreakResult breakBlock(BlockCoord pos, boolean start);

    void stopBreaking();

    void applyMove(MoveIntent intent);

    void stopMove();

    /** Number of items with this registry id in the player's inventory. */
    int countItem(String itemId);

    /** Human-readable world/player summary for task messages. */
    default String describe() {
        return "pos=" + this.position().brief() + " dim=" + this.dimension();
    }
}
