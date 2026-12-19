package dev.toolkit.core.automation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/**
 * At most one active task, plus a bounded FIFO of tasks waiting for it.
 *
 * <p>All safety rails live here, not in the individual tasks, so a new task
 * cannot forget one: the kill switch, an open container/GUI, death, a dimension
 * change, damage, the player's own input, the hard timeout and priority
 * preemption are all handled in {@link #tick()}. When a task stops, its
 * {@code onStop} runs once in the same tick.
 */
public final class TaskQueue {

    /** A new task gets this many ticks before physical input may preempt it. */
    private static final int INPUT_GRACE_TICKS = 10;

    private final TaskWorld world;
    private final Deque<Task> pending = new ArrayDeque<>();
    private final List<Task> history = new ArrayList<>();
    private Task active;
    private long activeStartTick;
    private String activeDimension;
    private long lastStopTick = -1;
    private String lastStop = "(none)";
    private boolean shaping = true;
    private Consumer<String> log = message -> System.out.println("[ToolkitAutomation] " + message);

    public TaskQueue(TaskWorld world) {
        this.world = world;
    }

    public void setLogger(Consumer<String> logger) {
        this.log = logger == null ? message -> {} : logger;
    }

    public void setShaping(boolean shaping) {
        this.shaping = shaping;
    }

    public boolean shaping() {
        return this.shaping;
    }

    public TaskWorld world() {
        return this.world;
    }

    /**
     * Enqueues a task. If nothing is running it starts now; if a lower-priority
     * task is running it preempts it. Returns the same task for status polling.
     * Refuses (rather than queueing) while a screen is open or the kill switch is
     * on, so a task can never start from behind a container.
     */
    public Task submit(Task task) {
        if (task == null) {
            throw new IllegalArgumentException("task is required");
        }
        if (this.world.killSwitch()) {
            task.refuse("kill switch is on; no task was queued");
            this.log.accept("REFUSED " + task.name() + ": kill switch on");
            return task;
        }
        if (this.world.screenOpen()) {
            task.refuse("a container/GUI screen is open; close it before starting automation");
            this.log.accept("REFUSED " + task.name() + ": screen open");
            return task;
        }
        if (this.active != null && task.priority() > this.active.priority()) {
            this.log.accept("PREEMPT " + this.active.name() + " by " + task.name()
                    + " (priority " + task.priority() + " > " + this.active.priority() + ")");
            cancelAndFinish("preempted by higher-priority task " + task.name(), this.world.tick());
            start(task);
            return task;
        }
        if (this.active == null) {
            start(task);
            return task;
        }
        if (this.pending.size() >= AutomationLimits.MAX_PENDING) {
            task.refuse("queue is full (" + AutomationLimits.MAX_PENDING + ")");
            this.log.accept("REFUSED " + task.name() + ": queue full");
            return task;
        }
        this.pending.add(task);
        this.log.accept("QUEUED " + task.name() + " behind " + this.active.name());
        return task;
    }

    /** Advances the queue one client tick. The caller advances world.tick() first. */
    public void tick() {
        long now = this.world.tick();
        if (this.world.killSwitch()) {
            if (this.active != null) {
                cancelAndFinish("kill switch", now);
            }
            if (!this.pending.isEmpty()) {
                this.log.accept("KILL cleared " + this.pending.size() + " pending task(s)");
                for (Task task : this.pending) {
                    task.refuse("kill switch cleared the queue");
                }
                this.pending.clear();
            }
            return;
        }
        if (this.active != null) {
            // Order matters: the cheapest and most important refusals first.
            if (this.world.screenOpen()) {
                cancelAndFinish("container/GUI screen open", now);
            } else if (this.world.dead()) {
                cancelAndFinish("player died", now);
            } else if (!this.activeDimension.equals(this.world.dimension())) {
                cancelAndFinish("dimension changed (was " + this.activeDimension + ")", now);
            } else if (this.world.damagedSinceLastPoll()) {
                cancelAndFinish("player took damage", now);
            } else if (now - this.activeStartTick > INPUT_GRACE_TICKS
                    && this.world.playerInputActive()) {
                cancelAndFinish("player used movement/attack input", now);
            } else if (now - this.activeStartTick >= this.active.timeoutTicks()) {
                this.active.timeOut(now, "timeout after " + (now - this.activeStartTick)
                        + " ticks (limit " + this.active.timeoutTicks() + ")");
                this.log.accept("TIMEOUT " + this.active.name() + ": " + this.active.message());
                finishActive(now);
            } else {
                // Movement intent is one tick only: a task that stops calling
                // drive() must not keep walking because the previous tick's
                // Intent is still latched. This also stops the "walk past the
                // block you are breaking" failure mode.
                this.world.stopMove();
                this.active.step(this.world);
                if (this.active.status().terminal()) {
                    this.log.accept(this.active.status().label() + " " + this.active.name()
                            + " in " + this.active.ticks() + " ticks: " + this.active.message());
                    finishActive(now);
                }
            }
        }
        if (this.active == null && !this.pending.isEmpty()) {
            start(this.pending.poll());
        }
    }

    /** Cancels the running task and every pending task (used by the UI STOP button). */
    public void cancelAll(String reason) {
        if (this.active != null) {
            cancelActive(reason);
            finishActive(this.world.tick());
        }
        for (Task task : this.pending) {
            task.refuse(reason);
        }
        this.pending.clear();
    }

    private void start(Task task) {
        if (this.world.killSwitch()) {
            task.refuse("kill switch is on");
            return;
        }
        if (this.world.screenOpen()) {
            task.refuse("a container/GUI screen is open");
            return;
        }
        this.active = task;
        this.activeStartTick = this.world.tick();
        this.activeDimension = this.world.dimension();
        task.begin(this.world, this.activeStartTick, this.shaping);
        this.log.accept("START " + task.name() + " " + task.describe()
                + " timeout=" + task.timeoutTicks() + " ticks");
        if (task.status().terminal()) {
            finishActive(this.world.tick());
        }
    }

    private void cancelActive(String reason) {
        this.active.cancel(this.world.tick(), reason);
        this.world.stopMove();
        this.log.accept("CANCEL " + this.active.name() + ": " + reason);
    }

    private void cancelAndFinish(String reason, long now) {
        if (this.active == null) {
            return;
        }
        cancelActive(reason);
        finishActive(now);
    }

    private void finishActive(long now) {
        if (this.active == null) {
            return;
        }
        Task done = this.active;
        done.finish(this.world, now);
        this.world.stopMove();
        this.active = null;
        this.lastStopTick = now;
        this.lastStop = done.name() + " " + done.status().label() + " after "
                + done.elapsedTicks() + " ticks (" + done.message() + ")";
        this.history.add(done);
        while (this.history.size() > 12) {
            this.history.remove(0);
        }
    }

    public Task active() {
        return this.active;
    }

    public boolean idle() {
        return this.active == null && this.pending.isEmpty();
    }

    public int pendingCount() {
        return this.pending.size();
    }

    public long lastStopTick() {
        return this.lastStopTick;
    }

    public String lastStop() {
        return this.lastStop;
    }

    public List<Task> history() {
        return Collections.unmodifiableList(this.history);
    }

    /** One line for the HUD. Never empty while something is running. */
    public String statusLine() {
        if (this.active != null) {
            return "AUTOMATION RUNNING: " + this.active.name() + "  tick="
                    + this.active.elapsedTicks() + "/" + this.active.timeoutTicks()
                    + "  " + this.active.progress();
        }
        if (!this.pending.isEmpty()) {
            return "AUTOMATION: " + this.pending.size() + " task(s) queued";
        }
        return "";
    }
}
