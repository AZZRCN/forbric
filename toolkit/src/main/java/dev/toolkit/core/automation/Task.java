package dev.toolkit.core.automation;

/**
 * One preemptible unit of work. A task has an explicit start, a per-tick body, a
 * stop hook, a success/failure outcome and a mandatory timeout; it never runs
 * "forever" and it holds no thread.
 *
 * <p>The queue owns the lifecycle. Subclasses only call {@link #succeed(String)}
 * or {@link #fail(String)} and implement the three hooks.
 */
public abstract class Task {

    private final int timeoutTicks;
    private TaskStatus status = TaskStatus.PENDING;
    private String message = "";
    private long startTick;
    private long endTick = -1;
    private int ticks;
    private boolean finishing;
    private boolean shapeMovement = true;
    private MotionShaper shaper;

    protected Task(int timeoutTicks) {
        this.timeoutTicks = AutomationLimits.clampDuration(timeoutTicks);
    }

    /** Stable short name shown in the HUD and the task list, e.g. {@code mine}. */
    public abstract String name();

    /** Higher priority tasks preempt a running lower-priority task. */
    public int priority() {
        return 0;
    }

    /** One line of parameters for the UI, e.g. {@code mine diamond_ore r=8 n=6}. */
    public abstract String describe();

    public final int timeoutTicks() {
        return this.timeoutTicks;
    }

    public final TaskStatus status() {
        return this.status;
    }

    public final String message() {
        return this.message;
    }

    public final long startTick() {
        return this.startTick;
    }

    public final long endTick() {
        return this.endTick;
    }

    public final int ticks() {
        return this.ticks;
    }

    /** Ticks this task has been running, or its total once finished. */
    public final int elapsedTicks() {
        return this.ticks;
    }

    public final void setShaping(boolean shaping) {
        this.shapeMovement = shaping;
    }

    protected final void succeed(String outcome) {
        this.status = TaskStatus.SUCCEEDED;
        this.message = outcome == null ? "done" : outcome;
    }

    protected final void fail(String reason) {
        this.status = TaskStatus.FAILED;
        this.message = reason == null ? "failed" : reason;
    }

    /** Subclasses may expose progress numbers to the proof driver. */
    public String progress() {
        return this.status.label() + " tick=" + this.ticks;
    }

    protected abstract void onStart(TaskWorld world);

    protected abstract void onTick(TaskWorld world);

    /** Called exactly once when the task leaves RUNNING, for cleanup. */
    protected void onStop(TaskWorld world, TaskStatus finalStatus) {}

    // ---------------------------------------------------------------- queue-only

    final void begin(TaskWorld world, long now, boolean shaping) {
        this.startTick = now;
        this.status = TaskStatus.RUNNING;
        this.message = "running";
        this.shapeMovement = shaping;
        this.shaper = new MotionShaper(now * 0x9E3779B97F4A7C15L + this.name().hashCode());
        this.onStart(world);
    }

    final void step(TaskWorld world) {
        this.ticks++;
        this.onTick(world);
    }

    final void finish(TaskWorld world, long now) {
        if (this.finishing) {
            return;
        }
        this.finishing = true;
        this.endTick = now;
        this.onStop(world, this.status);
    }

    final void timeOut(long now, String reason) {
        this.status = TaskStatus.TIMED_OUT;
        this.message = reason;
        this.endTick = now;
    }

    final void cancel(long now, String reason) {
        this.status = TaskStatus.CANCELLED;
        this.message = reason;
        this.endTick = now;
    }

    final void refuse(String reason) {
        this.status = TaskStatus.REFUSED;
        this.message = reason;
    }

    // ---------------------------------------------------------------- movement

    /**
     * Straight-line steering plus the lite step/jump/fall logic, then optional
     * cosmetic motion shaping. {@code mine} still uses this for its approach.
     */
    protected final void drive(TaskWorld world, Vec3 target) {
        MoveIntent intent = LiteWalk.intent(world, target);
        driveIntent(world, intent, world.position().horizontalDistance(target));
    }

    /**
     * Applies an already-computed movement intent (what {@link PathWalker}
     * produces) through the same cosmetic shaping and the same
     * {@link TaskWorld#applyMove} input layer. No second movement model.
     */
    protected final void driveIntent(TaskWorld world, MoveIntent intent, double remainingDistance) {
        if (intent == null) {
            intent = MoveIntent.IDLE;
        }
        if (this.shapeMovement && this.shaper != null && intent.forward()) {
            intent = this.shaper.shape(intent, this.ticks, remainingDistance);
        }
        world.applyMove(intent);
    }
}
