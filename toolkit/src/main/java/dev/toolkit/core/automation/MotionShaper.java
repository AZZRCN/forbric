package dev.toolkit.core.automation;

/**
 * Cosmetic motion shaping: a short ease-in, a slower approach close to the
 * target, a small yaw wobble and occasional short pauses. It makes generated
 * input look less robotic.
 *
 * <p>It is explicitly NOT anti-detection. It sends exactly the same inputs a
 * human would (forward/jump/yaw), does not touch packets, does not mimic a
 * specific anti-cheat's heuristics, and cannot hide the on-screen "automation
 * running" indicator. A remote server validates movement regardless, and using
 * automation there may get an account flagged.
 *
 * <p>Deterministic per task so a proof run can be reproduced (the seed comes
 * from the task's start tick and name).
 */
public final class MotionShaper {

    private static final int EASE_IN_TICKS = 10;
    private static final int PAUSE_PERIOD = 120;
    private static final int PAUSE_TICKS = 3;
    private static final double EASE_OUT_DISTANCE = 1.8;

    private final long seed;

    public MotionShaper(long seed) {
        this.seed = seed;
    }

    public MoveIntent shape(MoveIntent base, int taskTick, double remainingDistance) {
        if (!base.forward()) {
            return base;
        }
        boolean forward = true;
        // Ease in: hold the first two ticks, then every other tick for a moment.
        if (taskTick < EASE_IN_TICKS) {
            forward = taskTick >= 3 && taskTick % 2 == 0;
        }
        // Ease out: slow the last two blocks so the stop is not a wall-slam.
        if (remainingDistance < EASE_OUT_DISTANCE) {
            forward = taskTick % 2 != 0;
        }
        // A seeded, short pause every couple of seconds.
        long phase = Math.floorMod(taskTick + (this.seed & 0x7F), PAUSE_PERIOD);
        if (phase < PAUSE_TICKS) {
            forward = false;
        }
        if (!forward) {
            return new MoveIntent(base.yaw(), false, false, base.sneak(), "shaped: pause");
        }
        double wobbleDegrees = Math.sin((taskTick + (this.seed & 0xFF)) * 0.37) * 0.9;
        return new MoveIntent(base.yaw() + (float) wobbleDegrees, true,
                base.jump(), base.sneak(), base.note());
    }
}
