package dev.toolkit.core.automation;

import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.Reach;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Offline proof of the automation task engine. No Minecraft class is loaded and
 * no game process is started: {@code gradlew automationSelfTest}.
 *
 * <p>Covers the state machine (start/tick/stop), success, failure, timeout,
 * preemption by kill switch / screen / death / dimension / damage / player input
 * / higher priority, the immediate refusals, and the mine/walkTo algorithms
 * against a simulated flat world with blocks that can be broken.
 */
public final class AutomationSelfTest {

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        System.out.println("[AutomationSelfTest] task engine offline proof");
        testLifecycle();
        testTimeout();
        testKillSwitch();
        testScreenRefusalAndCancel();
        testDeathCancel();
        testDamageCancel();
        testPlayerInputCancel();
        testDimensionCancel();
        testPriorityPreemption();
        testQueueOrdering();
        testClamps();
        testFiltersAndDisclosure();
        testMotionShaping();
        testMine();
        testMineRevertedBreak();
        testMineNoTarget();
        testWalkTo();
        testWalkToRoutesAroundWall();
        testWalkToSealedBox();
        testWalkToPathConfig();
        System.out.println("[AutomationSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            throw new AssertionError(failures + " automation self-test check(s) failed");
        }
    }

    // --------------------------------------------------------------- fake world

    /**
     * A flat world: every block below y=63 is solid floor, everything else is air
     * unless {@link #place} added it. Movement is a deterministic 0.25 blocks/tick
     * in the yaw direction, with a crude one-block step when the intent jumps.
     */
    static final class FakeWorld implements TaskWorld {
        private long tick;
        private Vec3 position = new Vec3(0.5, 64.0, 0.5);
        private boolean onGround = true;
        private boolean screenOpen;
        private boolean dead;
        private boolean killSwitch;
        private boolean damage;
        private boolean input;
        private String dimension = "minecraft:overworld";
        private final Map<BlockCoord, String> blocks = new HashMap<>();
        private final Set<BlockCoord> damaging = new HashSet<>();
        private final Set<BlockCoord> water = new HashSet<>();
        private MoveIntent lastMove = MoveIntent.IDLE;
        private int movesApplied;
        private boolean revertBreaks;

        void advance() {
            this.tick++;
            if (this.lastMove.forward()) {
                double radians = Math.toRadians(this.lastMove.yaw() + 90.0);
                double dx = Math.cos(radians) * 0.25;
                double dz = Math.sin(radians) * 0.25;
                Vec3 next = this.position.add(dx, 0, dz);
                BlockCoord feet = BlockCoord.of(next.x(), next.y(), next.z());
                if (!isSolid(feet) && !isSolid(feet.offset(0, 1, 0))) {
                    this.position = next;
                } else if (this.lastMove.jump() && !isSolid(feet.offset(0, 1, 0))
                        && !isSolid(feet.offset(0, 2, 0))) {
                    this.position = next.add(0, 1, 0);
                }
            }
        }

        void place(int x, int y, int z, String id) {
            this.blocks.put(new BlockCoord(x, y, z), id);
        }

        void placeDamaging(int x, int y, int z, String id) {
            this.damaging.add(new BlockCoord(x, y, z));
        }

        void placeWater(int x, int y, int z) {
            this.water.add(new BlockCoord(x, y, z));
        }

        int solidBlocks() {
            return this.blocks.size();
        }

        @Override
        public long tick() {
            return this.tick;
        }

        @Override
        public Vec3 position() {
            return this.position;
        }

        @Override
        public boolean onGround() {
            return this.onGround;
        }

        @Override
        public boolean screenOpen() {
            return this.screenOpen;
        }

        @Override
        public boolean dead() {
            return this.dead;
        }

        @Override
        public boolean killSwitch() {
            return this.killSwitch;
        }

        @Override
        public boolean damagedSinceLastPoll() {
            boolean value = this.damage;
            this.damage = false;
            return value;
        }

        @Override
        public boolean playerInputActive() {
            return this.input;
        }

        @Override
        public String dimension() {
            return this.dimension;
        }

        @Override
        public boolean isAir(BlockCoord pos) {
            return !isSolid(pos);
        }

        @Override
        public boolean isSolid(BlockCoord pos) {
            // Mirror the real arena: the floor's top block is y=63, so the player
            // stands at feet y=64 and a block placed at y=64 is a feet-level wall.
            if (pos.y() <= 63) {
                return true;
            }
            return this.blocks.containsKey(pos);
        }

        @Override
        public String blockId(BlockCoord pos) {
            return this.blocks.getOrDefault(pos, pos.y() <= 63 ? "minecraft:stone" : "minecraft:air");
        }

        @Override
        public boolean isDamaging(BlockCoord pos) {
            return this.damaging.contains(pos);
        }

        @Override
        public boolean isWater(BlockCoord pos) {
            return this.water.contains(pos);
        }

        @Override
        public BlockCoord nearestMatch(BlockCoord center, int radius, BlockFilter filter, Set<BlockCoord> excluded) {
            BlockCoord best = null;
            double bestDistance = Double.MAX_VALUE;
            for (Map.Entry<BlockCoord, String> entry : this.blocks.entrySet()) {
                BlockCoord candidate = entry.getKey();
                if (excluded != null && excluded.contains(candidate)) {
                    continue;
                }
                if (!filter.matches(entry.getValue())) {
                    continue;
                }
                double dx = candidate.x() - center.x();
                double dy = candidate.y() - center.y();
                double dz = candidate.z() - center.z();
                if (Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))) > radius) {
                    continue;
                }
                double distance = dx * dx + dy * dy + dz * dz;
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = candidate;
                }
            }
            return best;
        }

        @Override
        public double reach() {
            return 3.0;
        }

        @Override
        public void lookAt(Vec3 target) {}

        @Override
        public void selectBestTool(BlockCoord pos) {}

        private final Map<BlockCoord, Integer> breakProgress = new HashMap<>();

        @Override
        public BreakResult breakBlock(BlockCoord pos, boolean start) {
            if (!this.blocks.containsKey(pos)) {
                return BreakResult.COMPLETE;
            }
            if (this.revertBreaks) {
                // Simulates a server rejecting a client-predicted break: the block
                // stays in the world even though the break call reported success.
                return BreakResult.COMPLETE;
            }
            int progress = this.breakProgress.merge(pos, 1, Integer::sum);
            if (progress >= 3) {
                this.blocks.remove(pos);
                this.breakProgress.remove(pos);
                return BreakResult.COMPLETE;
            }
            return BreakResult.IN_PROGRESS;
        }

        @Override
        public void stopBreaking() {}

        @Override
        public void applyMove(MoveIntent intent) {
            this.movesApplied++;
            this.lastMove = intent == null ? MoveIntent.IDLE : intent;
        }

        @Override
        public void stopMove() {
            this.lastMove = MoveIntent.IDLE;
        }

        @Override
        public int countItem(String itemId) {
            return 0;
        }
    }

    /** Records lifecycle calls so the queue can be checked without a game. */
    static final class ProbeTask extends Task {
        private final String label;
        private final int priority;
        private final int succeedAfterTicks;
        private int starts;
        private int ticks;
        private int stops;
        private TaskStatus stoppedAs;

        ProbeTask(String label, int priority, int succeedAfterTicks, int timeoutTicks) {
            super(timeoutTicks);
            this.label = label;
            this.priority = priority;
            this.succeedAfterTicks = succeedAfterTicks;
        }

        @Override
        public String name() {
            return this.label;
        }

        @Override
        public int priority() {
            return this.priority;
        }

        @Override
        public String describe() {
            return this.label;
        }

        @Override
        protected void onStart(TaskWorld world) {
            this.starts++;
        }

        @Override
        protected void onTick(TaskWorld world) {
            this.ticks++;
            if (this.succeedAfterTicks > 0 && this.ticks >= this.succeedAfterTicks) {
                succeed("reached " + this.succeedAfterTicks);
            }
        }

        @Override
        protected void onStop(TaskWorld world, TaskStatus finalStatus) {
            this.stops++;
            this.stoppedAs = finalStatus;
        }
    }

    private static void tick(FakeWorld world, TaskQueue queue) {
        world.advance();
        queue.tick();
    }

    private static void runUntilDone(FakeWorld world, TaskQueue queue, Task task, int maxTicks) {
        for (int i = 0; i < maxTicks && !task.status().terminal(); i++) {
            tick(world, queue);
        }
    }

    // ------------------------------------------------------------------- tests

    private static void testLifecycle() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("probe", 1, 5, 100);
        queue.submit(task);
        check("start runs exactly once", task.starts == 1);
        check("submitted task is RUNNING", task.status() == TaskStatus.RUNNING);
        for (int i = 0; i < 6; i++) {
            tick(world, queue);
        }
        check("task succeeds after its condition", task.status() == TaskStatus.SUCCEEDED);
        check("task tick body ran the expected number of ticks", task.ticks == 5);
        check("stop hook runs exactly once", task.stops == 1);
        check("stop hook sees the final status", task.stoppedAs == TaskStatus.SUCCEEDED);
        check("finished task is removed from the active slot", queue.idle());
        check("success message is recorded", task.message().contains("reached 5"));
    }

    private static void testTimeout() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("never", 1, -1, 5);
        queue.submit(task);
        for (int i = 0; i < 12; i++) {
            tick(world, queue);
        }
        check("task times out at its hard limit", task.status() == TaskStatus.TIMED_OUT);
        check("timeout message names the limit", task.message().contains("limit 5"));
        check("timeout still runs the stop hook", task.stops == 1 && task.stoppedAs == TaskStatus.TIMED_OUT);
    }

    private static void testKillSwitch() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("long", 1, -1, 500);
        queue.submit(task);
        tick(world, queue);
        tick(world, queue);
        int before = task.ticks;
        world.killSwitch = true;
        tick(world, queue);
        check("kill switch cancels the active task", task.status() == TaskStatus.CANCELLED);
        check("kill switch reason is recorded", task.message().contains("kill switch"));
        check("kill switch runs the stop hook", task.stops == 1);
        for (int i = 0; i < 5; i++) {
            tick(world, queue);
        }
        check("cancelled task receives no further ticks", task.ticks == before);
        ProbeTask refused = new ProbeTask("after-kill", 1, -1, 100);
        queue.submit(refused);
        check("submitting while killed is refused", refused.status() == TaskStatus.REFUSED);
        world.killSwitch = false;
        queue.submit(refused);
        check("same task can be submitted after the switch is off", refused.status() == TaskStatus.RUNNING
                || refused.status() == TaskStatus.PENDING);
    }

    private static void testScreenRefusalAndCancel() {
        FakeWorld world = new FakeWorld();
        world.screenOpen = true;
        TaskQueue queue = new TaskQueue(world);
        ProbeTask refused = new ProbeTask("screen", 1, -1, 100);
        queue.submit(refused);
        check("submission is refused while a container screen is open",
                refused.status() == TaskStatus.REFUSED);
        world.screenOpen = false;
        ProbeTask running = new ProbeTask("open-later", 1, -1, 100);
        queue.submit(running);
        tick(world, queue);
        world.screenOpen = true;
        tick(world, queue);
        check("opening a screen cancels the active task", running.status() == TaskStatus.CANCELLED);
        check("screen cancel reason is explicit", running.message().contains("screen"));
    }

    private static void testDeathCancel() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("dead", 1, -1, 100);
        queue.submit(task);
        tick(world, queue);
        world.dead = true;
        tick(world, queue);
        check("death cancels the active task", task.status() == TaskStatus.CANCELLED
                && task.message().contains("died"));
    }

    private static void testDamageCancel() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("hurt", 1, -1, 100);
        queue.submit(task);
        tick(world, queue);
        world.damage = true;
        tick(world, queue);
        check("new damage cancels the active task", task.status() == TaskStatus.CANCELLED
                && task.message().contains("damage"));
    }

    private static void testPlayerInputCancel() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("input", 1, -1, 100);
        queue.submit(task);
        world.input = true;
        for (int i = 0; i < 10; i++) {
            tick(world, queue);
        }
        check("physical input does not preempt during the start grace",
                task.status() == TaskStatus.RUNNING);
        tick(world, queue);
        check("physical input cancels after the grace", task.status() == TaskStatus.CANCELLED
                && task.message().contains("input"));
    }

    private static void testDimensionCancel() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask task = new ProbeTask("dim", 1, -1, 100);
        queue.submit(task);
        tick(world, queue);
        world.dimension = "minecraft:the_nether";
        tick(world, queue);
        check("dimension change cancels the active task", task.status() == TaskStatus.CANCELLED
                && task.message().contains("dimension"));
    }

    private static void testPriorityPreemption() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask low = new ProbeTask("walk", 10, -1, 200);
        ProbeTask high = new ProbeTask("mine", 20, -1, 200);
        queue.submit(low);
        tick(world, queue);
        queue.submit(high);
        check("a higher-priority task preempts the active one", low.status() == TaskStatus.CANCELLED
                && low.message().contains("preempted"));
        check("the higher-priority task is now active", high.status() == TaskStatus.RUNNING
                && queue.active() == high);
    }

    private static void testQueueOrdering() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        ProbeTask first = new ProbeTask("first", 10, 3, 100);
        ProbeTask second = new ProbeTask("second", 10, 3, 100);
        queue.submit(first);
        queue.submit(second);
        check("same-priority task waits instead of preempting", second.status() == TaskStatus.PENDING);
        runUntilDone(world, queue, first, 20);
        check("first task completed", first.status() == TaskStatus.SUCCEEDED);
        check("queued task starts after the first stops", second.status() == TaskStatus.RUNNING
                || second.status() == TaskStatus.SUCCEEDED);
        check("queue is not idle while the second task is pending/running", !queue.idle()
                || second.status() == TaskStatus.SUCCEEDED);
    }

    private static void testClamps() {
        MineTask task = new MineTask(BlockFilter.exact("diamond_ore"), 999, 999, 999_999);
        check("mine radius clamps to the hard maximum",
                task.radius() == AutomationLimits.MAX_RADIUS);
        check("mine count clamps to the hard maximum", task.count() == AutomationLimits.MAX_COUNT);
        check("mine duration clamps to the hard maximum",
                task.timeoutTicks() == AutomationLimits.MAX_DURATION_TICKS);
    }

    private static void testFiltersAndDisclosure() {
        check("exact filter matches a normalized id",
                BlockFilter.exact("stone").matches("minecraft:stone"));
        check("exact filter rejects another block",
                !BlockFilter.exact("stone").matches("minecraft:diamond_ore"));
        check("contains filter finds ores", BlockFilter.contains("_ore").matches("minecraft:iron_ore"));
        check("automation badge is LOCK", AutomationDisclosure.badge() == Badge.SERVER_VALIDATED
                && AutomationDisclosure.compactBadge().equals("LOCK"));
        check("automation badge is derived from the declared reach",
                AutomationDisclosure.badge() == Badge.derive(AutomationDisclosure.reach()));
        check("automation disclosure states the remote limit",
                AutomationDisclosure.REMOTE_NOTE.contains("server validates movement and breaking"));
    }

    private static void testMotionShaping() {
        MotionShaper shaper = new MotionShaper(1234L);
        MoveIntent base = new MoveIntent(90.0F, true, false, false, "walking");
        int forward = 0;
        for (int tick = 0; tick < 40; tick++) {
            MoveIntent shaped = shaper.shape(base, tick, 5.0);
            if (shaped.forward()) {
                forward++;
            }
        }
        check("shaping still produces forward movement", forward > 20);
        check("shaping introduces pauses", forward < 40);
        MoveIntent wobbled = shaper.shape(base, 30, 5.0);
        check("shaping adds a small yaw wobble", wobbled.yaw() != base.yaw());
    }

    private static void testMine() {
        FakeWorld world = new FakeWorld();
        world.place(6, 64, 0, "minecraft:diamond_ore");
        world.place(7, 64, 0, "minecraft:diamond_ore");
        world.place(8, 64, 0, "minecraft:diamond_ore");
        world.place(9, 64, 0, "minecraft:diamond_ore");
        TaskQueue queue = new TaskQueue(world);
        MineTask mine = new MineTask(BlockFilter.exact("minecraft:diamond_ore"), 12, 3, 500);
        queue.submit(mine);
        runUntilDone(world, queue, mine, 800);
        check("mine breaks the requested number of blocks", mine.brokenCount() == 3);
        check("mine reports success", mine.status() == TaskStatus.SUCCEEDED);
        check("mine actually removed the blocks from the simulated world",
                world.isAir(new BlockCoord(6, 64, 0)) && world.isAir(new BlockCoord(7, 64, 0))
                        && world.isAir(new BlockCoord(8, 64, 0)));
        check("mine left the fourth block untouched", !world.isAir(new BlockCoord(9, 64, 0)));
        check("mine walked toward its targets", world.movesApplied > 0);
        check("mine success message carries the numbers", mine.message().contains("broke 3"));
    }

    private static void testMineRevertedBreak() {
        FakeWorld world = new FakeWorld();
        world.revertBreaks = true;
        world.place(2, 64, 0, "minecraft:diamond_block");
        TaskQueue queue = new TaskQueue(world);
        MineTask mine = new MineTask(BlockFilter.exact("minecraft:diamond_block"), 8, 1, 200);
        queue.submit(mine);
        runUntilDone(world, queue, mine, 300);
        check("mine does not count a break the world rejected", mine.brokenCount() == 0);
        check("mine fails when every apparent break was reverted",
                mine.status() == TaskStatus.FAILED);
    }

    private static void testMineNoTarget() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        MineTask mine = new MineTask(BlockFilter.exact("minecraft:diamond_ore"), 8, 2, 200);
        queue.submit(mine);
        runUntilDone(world, queue, mine, 300);
        check("mine fails when the radius contains no target",
                mine.status() == TaskStatus.FAILED && mine.message().contains("no id="));
    }

    private static void testWalkTo() {
        FakeWorld world = new FakeWorld();
        TaskQueue queue = new TaskQueue(world);
        WalkToTask walk = new WalkToTask(6.5, 64.0, 0.5, 400);
        queue.submit(walk);
        runUntilDone(world, queue, walk, 500);
        check("walkTo arrives", walk.status() == TaskStatus.SUCCEEDED);
        check("walkTo arrives within the horizontal tolerance",
                world.position().horizontalDistance(walk.target()) <= 0.8);
        check("walkTo travelled roughly the requested distance", walk.pathLength() >= 5.0);
        check("walkTo success message carries the numbers", walk.message().contains("path length"));
    }

    private static void testWalkToRoutesAroundWall() {
        FakeWorld world = new FakeWorld();
        // A two-high wall across the straight line: the old lite walk could only
        // stop against it. A* must route around it and still arrive.
        for (int z = -1; z <= 1; z++) {
            world.place(3, 64, z, "minecraft:stone");
            world.place(3, 65, z, "minecraft:stone");
        }
        TaskQueue queue = new TaskQueue(world);
        WalkToTask walk = new WalkToTask(8.5, 64.0, 0.5, 600);
        queue.submit(walk);
        runUntilDone(world, queue, walk, 700);
        check("walkTo routes around a wall instead of stopping at it",
                walk.status() == TaskStatus.SUCCEEDED);
        check("the detour path is longer than the straight line",
                walk.pathLength() > 8.0);
        check("walkTo used a real plan with nodes", walk.nodeCount() > 0);
        check("walkTo reports the pathfinding numbers", walk.message().contains("nodes="));
    }

    private static void testWalkToSealedBox() {
        FakeWorld world = new FakeWorld();
        // A 3x3x3 stone shell with a sealed air pocket at (6,64..65,0).
        for (int x = 5; x <= 7; x++) {
            for (int y = 64; y <= 65; y++) {
                for (int z = -1; z <= 1; z++) {
                    world.place(x, y, z, "minecraft:stone");
                }
            }
        }
        for (int x = 5; x <= 7; x++) {
            for (int z = -1; z <= 1; z++) {
                world.place(x, 66, z, "minecraft:stone");
            }
        }
        // Open the pocket again.
        world.blocks.remove(new BlockCoord(6, 64, 0));
        world.blocks.remove(new BlockCoord(6, 65, 0));

        TaskQueue queue = new TaskQueue(world);
        WalkToTask walk = new WalkToTask(6.5, 64.0, 0.5, 500);
        queue.submit(walk);
        runUntilDone(world, queue, walk, 600);
        check("a sealed-box target fails instead of hanging",
                walk.status() == TaskStatus.FAILED);
        check("the failure names the reason 'target unreachable'",
                walk.message().contains("target unreachable"));
        check("the failure arrived within the search budget",
                walk.elapsedTicks() <= 2);
        check("the sealed-box search still reports its node count",
                walk.nodesExpanded() > 0);
        check("the named status is TARGET_UNREACHABLE",
                walk.pathStatus() == PathStatus.TARGET_UNREACHABLE);
    }

    private static void testWalkToPathConfig() {
        WalkToTask task = new WalkToTask(1.5, 64.0, 0.5, 200,
                PathConfig.search(123, 250, 2));
        check("walkTo keeps the node budget it was given", task.pathConfig().nodeBudget() == 123);
        check("walkTo keeps the time budget it was given", task.pathConfig().timeBudgetMs() == 250);
        check("walkTo keeps the configured drop limit", task.pathConfig().maxDrop() == 2);
        check("walkTo keeps the old constructor signature and defaults",
                new WalkToTask(1.0, 64.0, 0.5, 200).pathConfig().nodeBudget()
                        == PathConfig.DEFAULT_NODE_BUDGET);
    }

    private static void check(String description, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("[AutomationSelfTest] FAIL " + description);
        } else {
            System.out.println("[AutomationSelfTest] ok   " + description);
        }
    }
}
