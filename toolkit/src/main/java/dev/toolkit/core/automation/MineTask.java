package dev.toolkit.core.automation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code mine(filter, radius, count)}: find the nearest matching block, approach
 * it with {@link LiteWalk}, break it through the normal destroy path with the
 * best hotbar tool, walk over the drop, then repeat until {@code count} blocks
 * have been broken or the radius is exhausted.
 *
 * <p>Every block break is the same client action a player produces; there is no
 * direct world write and no packet construction. The radius and duration are
 * clamped by {@link AutomationLimits} in the constructor.
 */
public final class MineTask extends Task {

    public enum Phase {
        SCAN, APPROACH, BREAK, CONFIRM, COLLECT
    }

    private static final int SCAN_INTERVAL_TICKS = 8;
    private static final int MAX_APPROACH_TICKS = 220;
    private static final int MAX_BREAK_TICKS = 240;
    private static final int CONFIRM_TICKS = 4;
    private static final int MAX_COLLECT_TICKS = 35;

    private final BlockFilter filter;
    private final int radius;
    private final int count;

    private final Set<BlockCoord> blacklist = new HashSet<>();
    private final List<BlockCoord> brokenTargets = new ArrayList<>();

    private BlockCoord origin;
    private BlockCoord target;
    private Phase phase = Phase.SCAN;
    private int scanCooldown;
    private int approachTicks;
    private int settleTicks;
    private int breakTicks;
    private int confirmTicks;
    private int collectTicks;
    private int brokenCount;
    private long lastBreakTick = -1;
    private String note = "";

    public MineTask(BlockFilter filter, int radius, int count, int timeoutTicks) {
        super(timeoutTicks);
        if (filter == null) {
            throw new IllegalArgumentException("a mine task needs a block filter");
        }
        this.filter = filter;
        this.radius = AutomationLimits.clampRadius(radius);
        this.count = AutomationLimits.clampCount(count);
    }

    public BlockFilter filter() {
        return this.filter;
    }

    public int radius() {
        return this.radius;
    }

    public int count() {
        return this.count;
    }

    public int brokenCount() {
        return this.brokenCount;
    }

    public long lastBreakTick() {
        return this.lastBreakTick;
    }

    public List<BlockCoord> brokenTargets() {
        return List.copyOf(this.brokenTargets);
    }

    public BlockCoord origin() {
        return this.origin;
    }

    public BlockCoord currentTarget() {
        return this.target;
    }

    public Phase phase() {
        return this.phase;
    }

    @Override
    public String name() {
        return "mine";
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public String describe() {
        return "mine " + this.filter.describe() + " radius=" + this.radius + " count=" + this.count;
    }

    @Override
    public String progress() {
        return "broke=" + this.brokenCount + "/" + this.count + " phase=" + this.phase
                + " target=" + (this.target == null ? "-" : this.target.brief());
    }

    @Override
    protected void onStart(TaskWorld world) {
        this.origin = BlockCoord.of(world.position().x(), world.position().y(), world.position().z());
        this.phase = Phase.SCAN;
        this.scanCooldown = 0;
        this.note = "origin=" + this.origin.brief();
    }

    @Override
    protected void onTick(TaskWorld world) {
        switch (this.phase) {
            case SCAN -> scan(world);
            case APPROACH -> approach(world);
            case BREAK -> breaking(world);
            case CONFIRM -> confirming(world);
            case COLLECT -> collecting(world);
        }
    }

    private void scan(TaskWorld world) {
        if (this.scanCooldown-- > 0) {
            return;
        }
        BlockCoord found = world.nearestMatch(this.origin, this.radius, this.filter, this.blacklist);
        if (found == null) {
            if (this.brokenCount > 0) {
                succeed("broke " + this.brokenCount + "/" + this.count + " in "
                        + ticks() + " ticks; no more " + this.filter.describe()
                        + " within radius " + this.radius + " of " + this.origin.brief()
                        + "; final " + world.position().brief());
            } else {
                fail("no " + this.filter.describe() + " within radius " + this.radius
                        + " of " + this.origin.brief());
            }
            return;
        }
        this.target = found;
        this.approachTicks = 0;
        this.settleTicks = 0;
        this.phase = Phase.APPROACH;
        this.note = "target=" + found.brief();
    }

    private void approach(TaskWorld world) {
        if (this.target == null) {
            this.phase = Phase.SCAN;
            return;
        }
        if (world.isAir(this.target)) {
            // Someone else removed it (or it fell): never count it.
            this.blacklist.add(this.target);
            this.phase = Phase.SCAN;
            return;
        }
        double distance = this.target.distanceTo(world.position());
        // Stop well inside reach: the integrated/remote server sees the player's
        // position a tick or two behind, so breaking at the edge of reach is the
        // classic way to get a break rejected. Settle for a few ticks first.
        double breakRange = world.reach() * 0.55;
        if (distance <= breakRange) {
            world.lookAt(this.target.center());
            if (++this.settleTicks < 5) {
                return;
            }
            world.selectBestTool(this.target);
            BreakResult started = world.breakBlock(this.target, true);
            this.breakTicks = 0;
            this.phase = Phase.BREAK;
            this.note = "breaking " + this.target.brief() + " distance=" + round(distance)
                    + " start=" + started;
            if (started == BreakResult.FAILED) {
                world.stopBreaking();
                this.blacklist.add(this.target);
                this.phase = Phase.SCAN;
            }
            return;
        }
        this.settleTicks = 0;
        if (++this.approachTicks > MAX_APPROACH_TICKS) {
            this.blacklist.add(this.target);
            this.note = "gave up approaching " + this.target.brief();
            this.phase = Phase.SCAN;
            return;
        }
        drive(world, this.target.center());
    }

    private void breaking(TaskWorld world) {
        if (this.target == null) {
            this.phase = Phase.SCAN;
            return;
        }
        if (++this.breakTicks > MAX_BREAK_TICKS) {
            world.stopBreaking();
            this.blacklist.add(this.target);
            this.phase = Phase.SCAN;
            return;
        }
        world.lookAt(this.target.center());
        BreakResult result = world.breakBlock(this.target, false);
        if (result == BreakResult.COMPLETE || world.isAir(this.target)) {
            world.stopBreaking();
            // The client can accept a break the server will reject (remote reach or
            // protection). Do not count it yet; CONFIRM re-checks that the block
            // really stays air before the task claims a break.
            this.confirmTicks = 0;
            this.phase = Phase.CONFIRM;
        } else if (result == BreakResult.FAILED) {
            world.stopBreaking();
            this.blacklist.add(this.target);
            this.phase = Phase.SCAN;
        }
    }

    private void confirming(TaskWorld world) {
        if (this.target == null) {
            this.phase = Phase.SCAN;
            return;
        }
        if (!world.isAir(this.target)) {
            // The world kept the block: never report this as a break.
            this.blacklist.add(this.target);
            this.note = "break reverted at " + this.target.brief() + " (not counted)";
            System.out.println("[ToolkitAutomation] MINE break reverted at "
                    + this.target.brief() + " (server/client kept the block; not counted)");
            this.phase = Phase.SCAN;
            return;
        }
        if (++this.confirmTicks < CONFIRM_TICKS) {
            return;
        }
        this.brokenCount++;
        this.lastBreakTick = world.tick();
        this.brokenTargets.add(this.target);
        this.phase = Phase.COLLECT;
        this.collectTicks = 0;
    }

    private void collecting(TaskWorld world) {
        if (++this.collectTicks >= MAX_COLLECT_TICKS || world.position().horizontalDistance(this.target.center()) < 1.0) {
            if (this.brokenCount >= this.count) {
                succeed("broke " + this.brokenCount + " blocks in " + ticks() + " ticks"
                        + " (filter " + this.filter.describe() + ", radius " + this.radius
                        + "); final " + world.position().brief());
            } else {
                this.phase = Phase.SCAN;
                this.scanCooldown = SCAN_INTERVAL_TICKS;
            }
            return;
        }
        drive(world, this.target.center());
    }

    private static String round(double value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }
}
