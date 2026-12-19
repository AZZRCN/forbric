package dev.toolkit.client.automation;

import dev.toolkit.client.I18n;
import dev.toolkit.client.RowListWidget;
import dev.toolkit.core.automation.AutomationDisclosure;
import dev.toolkit.core.automation.AutomationLimits;
import dev.toolkit.core.automation.BlockFilter;
import dev.toolkit.core.automation.MineTask;
import dev.toolkit.core.automation.Task;
import dev.toolkit.core.automation.TaskQueue;
import dev.toolkit.core.automation.TaskStatus;
import dev.toolkit.core.automation.WalkToTask;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * The Automation tab. Self-contained: it creates its own widgets and draws its
 * own panel, so the editor only has to add a tab entry and delegate here.
 *
 * <p>Shows the derived capability badge (LOCK), the one-line remote note, the
 * task parameters, the run state, the physics-tuning panel, and the mandatory
 * disclosure about motion shaping. There is no "hide indicator" control.
 *
 * <p>Layout is a single measured vertical flow, not fixed offsets: every row is
 * placed after the previous one using the real font height, labels are inline
 * with their fields, and the whole flow scrolls under a clip when the logical
 * screen is too short (GUI scale 4). Widget visibility is tracked exhaustively:
 * an untracked widget used to leak onto every other tab. Label widths are
 * measured from the translated text, so a longer Chinese label still lays out.
 */
public final class AutomationTab {

    private static final int LINE = 10;
    private static final int ROW = 20;
    private static final int BAR = 18;

    private final Screen owner;
    private final Minecraft minecraft;
    private final Font font;
    private final List<AbstractWidget> widgets = new ArrayList<>();

    private EditBox mineId;
    private EditBox mineRadius;
    private EditBox mineCount;
    private EditBox walkX;
    private EditBox walkYBox;
    private EditBox walkZ;
    private EditBox gravity;
    private EditBox friction;
    private EditBox airDrag;
    private EditBox stepHeight;
    private EditBox jumpStrength;
    private EditBox maxFall;
    private Button mineButton;
    private Button walkButton;
    private Button stopButton;
    private Button clearButton;
    private Button shapeButton;
    private Button applyButton;
    private Button resetButton;
    private Button jesusButton;
    private RowListWidget history;
    private int width;
    private int height;
    private int contentTop = 26;
    private int viewportBottom;
    private int frames;

    // ---- measured flow rows (absolute y after scrolling)
    private int headerY;
    private int mineY;
    private int walkY;
    private int stopY;
    private int physicsY;
    private int physicsButtonsY;
    private int noteY;
    private int historyY;
    private int historyHeight;
    private int contentHeight;
    private int maxScroll;
    private int scroll;
    private int physicsButtonsX;

    private String status = I18n.s("toolkit.automation.status.default",
            AutomationLimits.MAX_RADIUS, AutomationLimits.MAX_DURATION_TICKS);
    private int statusColor = dev.toolkit.client.UiColors.NEUTRAL;

    public AutomationTab(Screen owner, Minecraft minecraft) {
        this.owner = owner;
        this.minecraft = minecraft;
        this.font = minecraft.font;
    }

    public List<AbstractWidget> widgets() {
        return this.widgets;
    }

    public int viewportBottom() {
        return this.viewportBottom;
    }

    public void init(Consumer<AbstractWidget> add, int width, int height) {
        init(add, width, height, 26);
    }

    public void init(Consumer<AbstractWidget> add, int width, int height, int contentTop) {
        this.width = width;
        this.height = height;
        this.contentTop = contentTop;
        this.viewportBottom = height - 38;
        this.widgets.clear();
        this.scroll = 0;

        // Every widget is tracked, including the physics boxes and the shaping
        // button; before this, those were registered with the screen but missing
        // from widgets(), so they stayed visible on every other tab.
        this.mineId = add(add, box("minecraft:diamond_ore"));
        this.mineRadius = add(add, box("8"));
        this.mineCount = add(add, box("6"));
        this.mineButton = add(add, Button.builder(I18n.c("toolkit.automation.mine.start"),
                button -> startMine()).build());
        this.walkX = add(add, box("0"));
        this.walkYBox = add(add, box("64"));
        this.walkZ = add(add, box("0"));
        this.walkButton = add(add, Button.builder(I18n.c("toolkit.automation.walk.start"),
                button -> startWalk()).build());
        this.stopButton = add(add, Button.builder(I18n.c("toolkit.automation.stop"),
                button -> stop()).build());
        this.clearButton = add(add, Button.builder(I18n.c("toolkit.automation.clear"),
                button -> clearKill()).build());
        this.shapeButton = add(add, Button.builder(shapeLabel(), button -> toggleShaping()).build());
        this.gravity = add(add, box("0"));
        this.friction = add(add, box("0"));
        this.airDrag = add(add, box("0"));
        this.stepHeight = add(add, box("0"));
        this.jumpStrength = add(add, box("0"));
        this.applyButton = add(add, Button.builder(I18n.c("toolkit.automation.physics.apply"),
                button -> applyPhysics()).build());
        this.resetButton = add(add, Button.builder(I18n.c("toolkit.automation.physics.reset"),
                button -> resetPhysics()).build());
        this.maxFall = add(add, box("3.92"));
        this.jesusButton = add(add, Button.builder(jesusLabel(), button -> toggleJesus()).build());
        this.history = add(add, new RowListWidget(10, 0, width - 20, 44, this.font));
        this.history.setOnSelect(row -> {
            if (row.payload() instanceof Task task) {
                this.status = I18n.s("toolkit.automation.history.selected",
                        I18n.s(task.status().key()), describeTask(task), pathReason(task));
                this.statusColor = dev.toolkit.client.UiColors.task(task.status());
            }
        });
        this.history.setColorResolver(row -> row.payload() instanceof Task task
                ? dev.toolkit.client.UiColors.task(task.status())
                : dev.toolkit.client.UiColors.HEADING);

        // Defaults from the live player, so walkTo is one click away from useful.
        if (this.minecraft.player != null) {
            this.walkX.setValue(fmtCoord(this.minecraft.player.getX()));
            this.walkYBox.setValue(fmtCoord(this.minecraft.player.getY()));
            this.walkZ.setValue(fmtCoord(this.minecraft.player.getZ()));
        }
        syncPhysicsBoxes();
        layout();
        refresh();
    }

    private EditBox box(String value) {
        EditBox box = new EditBox(this.font, 0, 0, 40, BAR, I18n.c("toolkit.automation.param"));
        box.setMaxLength(80);
        box.setValue(value);
        return box;
    }

    /**
     * Registers a widget with the screen AND records it in this tab's visibility
     * list. Tracking every widget is what keeps an Automation control from
     * leaking onto the other tabs (the earlier bug: the physics boxes and the
     * shaping button were never hidden).
     */
    private <T extends AbstractWidget> T add(Consumer<AbstractWidget> add, T widget) {
        add.accept(widget);
        this.widgets.add(widget);
        return widget;
    }

    private static void place(AbstractWidget widget, int x, int y, int width, int height) {
        widget.setX(x);
        widget.setY(y);
        widget.setWidth(width);
        widget.setHeight(height);
    }

    /**
     * Single vertical flow. Fixed rows are measured first, then the history list
     * takes whatever is left; if even the minimum list does not fit, the flow
     * becomes scrollable and the editor clips it.
     */
    private void layout() {
        int left = 10;
        int avail = this.width - 20;
        int top = this.contentTop + 2;

        int offset = 0;
        int headerOffset = offset;
        offset += 5 * LINE;
        int mineOffset = offset;
        offset += ROW;
        int walkOffset = offset;
        offset += ROW;
        int stopOffset = offset;
        offset += ROW;
        int physicsOffset = offset;
        offset += ROW;
        int actionsOffset = offset;
        offset += ROW;
        int noteOffset = offset;
        offset += LINE;
        int fixed = offset;

        int listHeight = Math.max(44, this.viewportBottom - (top + fixed));
        this.contentHeight = fixed + listHeight;
        int viewHeight = Math.max(20, this.viewportBottom - top);
        this.maxScroll = Math.max(0, this.contentHeight - viewHeight);
        this.scroll = Math.max(0, Math.min(this.scroll, this.maxScroll));

        int slide = -this.scroll;
        this.headerY = top + headerOffset + slide;
        this.mineY = top + mineOffset + slide;
        this.walkY = top + walkOffset + slide;
        this.stopY = top + stopOffset + slide;
        this.physicsY = top + physicsOffset + slide;
        this.physicsButtonsY = top + actionsOffset + slide;
        this.noteY = top + noteOffset + slide;
        this.historyY = top + fixed + slide;
        this.historyHeight = listHeight;

        // ---- mine row
        int labelWidth = this.font.width(I18n.s("toolkit.automation.label.mine")) + 4;
        int startWidth = Math.max(60, this.font.width(I18n.s("toolkit.automation.mine.start")) + 12);
        int radiusWidth = 34;
        int countWidth = 34;
        int idWidth = Math.max(60, Math.min(170,
                avail - labelWidth - radiusWidth - countWidth - startWidth - 16));
        int x = left + labelWidth;
        place(this.mineId, x, this.mineY, idWidth, BAR);
        x += idWidth + 4;
        place(this.mineRadius, x, this.mineY, radiusWidth, BAR);
        x += radiusWidth + 4;
        place(this.mineCount, x, this.mineY, countWidth, BAR);
        x += countWidth + 4;
        place(this.mineButton, x, this.mineY, startWidth, BAR);

        // ---- walkTo row
        labelWidth = this.font.width(I18n.s("toolkit.automation.label.walk")) + 4;
        int walkButtonWidth = Math.max(66, this.font.width(I18n.s("toolkit.automation.walk.start")) + 12);
        int walkWidth = Math.max(42, Math.min(62,
                (avail - labelWidth - walkButtonWidth - 16) / 3));
        x = left + labelWidth;
        place(this.walkX, x, this.walkY, walkWidth, BAR);
        x += walkWidth + 4;
        place(this.walkYBox, x, this.walkY, walkWidth, BAR);
        x += walkWidth + 4;
        place(this.walkZ, x, this.walkY, walkWidth, BAR);
        x += walkWidth + 4;
        place(this.walkButton, x, this.walkY, walkButtonWidth, BAR);

        // ---- kill switch / shaping row: three buttons divided from the width
        int stopWidth = Math.max(60, (avail - 8) / 3);
        int clearWidth = Math.max(60, (avail - 8) / 3);
        int shapeWidth = Math.max(60, avail - stopWidth - clearWidth - 8);
        place(this.stopButton, left, this.stopY, stopWidth, BAR);
        place(this.clearButton, left + stopWidth + 4, this.stopY, clearWidth, BAR);
        place(this.shapeButton, left + stopWidth + clearWidth + 8, this.stopY, shapeWidth, BAR);

        // ---- physics fields: label inline, six boxes on one measured row
        labelWidth = this.font.width(I18n.s("toolkit.automation.label.physics")) + 4;
        int boxWidth = Math.max(26, Math.min(46, (avail - labelWidth - 26) / 6));
        x = left + labelWidth;
        for (EditBox field : new EditBox[]{this.gravity, this.friction, this.airDrag,
                this.stepHeight, this.jumpStrength, this.maxFall}) {
            place(field, x, this.physicsY, boxWidth, BAR);
            x += boxWidth + 4;
        }

        // ---- action row: Apply / Reset / Walk on water, all on one measured row
        int applyWidth = Math.max(66, this.font.width(I18n.s("toolkit.automation.physics.apply")) + 12);
        int resetWidth = Math.max(44, this.font.width(I18n.s("toolkit.automation.physics.reset")) + 12);
        place(this.applyButton, left, this.physicsButtonsY, applyWidth, BAR);
        place(this.resetButton, left + applyWidth + 4, this.physicsButtonsY, resetWidth, BAR);
        int jesusWidth = Math.max(96, Math.min(avail - applyWidth - resetWidth - 8,
                this.font.width(jesusLabel().getString()) + 12));
        place(this.jesusButton, left + applyWidth + resetWidth + 8, this.physicsButtonsY,
                jesusWidth, BAR);
        this.physicsButtonsX = left + applyWidth + resetWidth + jesusWidth + 12;

        place(this.history, left, this.historyY, avail, this.historyHeight);
    }

    public void refresh() {
        if (this.history == null) {
            return;
        }
        TaskQueue queue = AutomationClient.queue(this.minecraft);
        List<RowListWidget.Row> rows = new ArrayList<>();
        if (queue.active() != null) {
            rows.add(new RowListWidget.Row(I18n.s("toolkit.automation.history.running",
                    describeTask(queue.active()), queue.active().elapsedTicks()),
                    queue.active(), 0, false));
        }
        List<Task> events = queue.history();
        int chars = Math.max(20, (this.width - 40) / 6);
        for (int i = events.size() - 1; i >= 0; i--) {
            Task task = events.get(i);
            rows.add(new RowListWidget.Row("["
                    + I18n.s(task.status().key()) + "] " + describeTask(task)
                    + "  -  " + trim(pathReason(task), chars), task, 0, false));
        }
        this.history.setRows(rows);
        if (this.shapeButton != null) {
            this.shapeButton.setMessage(shapeLabel());
        }
        if (this.jesusButton != null) {
            this.jesusButton.setMessage(jesusLabel());
        }
    }

    /** Localized parameters of a task, built from its structured fields. */
    private static String describeTask(Task task) {
        if (task instanceof WalkToTask walk) {
            return I18n.s("toolkit.automation.task.walk", fmtCoord(walk.target().x()),
                    fmtCoord(walk.target().y()), fmtCoord(walk.target().z()));
        }
        if (task instanceof MineTask mine) {
            return I18n.s("toolkit.automation.task.mine", mine.filter().describe(),
                    mine.radius(), mine.count());
        }
        return task.describe();
    }

    /** The named reason a task is in its current state, translated. */
    private static String pathReason(Task task) {
        if (task instanceof WalkToTask walk && task.status() == TaskStatus.FAILED) {
            return I18n.s(walk.pathStatus().key());
        }
        if (task instanceof MineTask mine && task.status() == TaskStatus.FAILED) {
            return I18n.s("toolkit.automation.task.mine.none", mine.filter().describe(),
                    mine.radius());
        }
        return I18n.s(task.status().key());
    }

    /**
     * Summary of the two most recent {@code walkTo} tasks. The messages already
     * carry the pathfinding numbers and the named reason; this makes them visible
     * without scrolling the history list (the evidence screenshot shows them).
     */
    private List<PathLine> pathLines() {
        TaskQueue queue = AutomationClient.queue(this.minecraft);
        List<WalkToTask> walks = new ArrayList<>();
        if (queue.active() instanceof WalkToTask activeWalk) {
            walks.add(activeWalk);
        }
        List<Task> events = queue.history();
        for (int i = events.size() - 1; i >= 0 && walks.size() < 3; i--) {
            if (events.get(i) instanceof WalkToTask walk) {
                walks.add(walk);
            }
        }
        List<PathLine> lines = new ArrayList<>();
        lines.add(new PathLine(I18n.s("toolkit.automation.path.none"),
                dev.toolkit.client.UiColors.MUTED));
        if (walks.isEmpty()) {
            return lines;
        }
        lines.clear();
        for (int i = 0; i < walks.size() && i < 3; i++) {
            lines.add(formatWalk(walks.get(i)));
        }
        return lines;
    }

    private record PathLine(String text, int color) {}

    /** Compact, legible path numbers; the named reason is translated, never dropped. */
    private static PathLine formatWalk(WalkToTask walk) {
        if (walk.status() == TaskStatus.RUNNING) {
            return new PathLine(I18n.s("toolkit.automation.path.running", walk.nodeCount(),
                    walk.replans(), trimNumber(walk.bestDistance()), walk.elapsedTicks()),
                    dev.toolkit.client.UiColors.WARN);
        }
        if (walk.status() == TaskStatus.SUCCEEDED) {
            return new PathLine(I18n.s("toolkit.automation.path.succeeded",
                    String.format(Locale.ROOT, "%.2f", walk.bestDistance()),
                    String.format(Locale.ROOT, "%.2f", walk.pathLength()),
                    String.format(Locale.ROOT, "%.2f", walk.plannedLength()),
                    walk.nodeCount(), walk.nodesExpanded(), walk.replans(), walk.elapsedTicks()),
                    dev.toolkit.client.UiColors.OK);
        }
        return new PathLine(I18n.s("toolkit.automation.path.failed",
                I18n.s(walk.pathStatus().key()), walk.nodesExpanded(),
                String.format(Locale.ROOT, "%.2f", walk.planMillis()), walk.elapsedTicks()),
                dev.toolkit.client.UiColors.LOCK);
    }

    private Component jesusLabel() {
        boolean on = dev.toolkit.client.rules.RulesClient.engine(this.minecraft).enabled("jesus");
        return I18n.c("toolkit.automation.jesus", I18n.s(on
                ? "toolkit.automation.state.on" : "toolkit.automation.state.off"));
    }

    private void toggleJesus() {
        dev.toolkit.core.rules.RuleEngine engine =
                dev.toolkit.client.rules.RulesClient.engine(this.minecraft);
        boolean next = !engine.enabled("jesus");
        engine.setEnabled("jesus", next);
        this.status = I18n.s("toolkit.automation.status.jesus", I18n.s(next
                ? "toolkit.automation.state.on" : "toolkit.automation.state.off"));
        this.statusColor = next ? dev.toolkit.client.UiColors.OK
                : dev.toolkit.client.UiColors.NEUTRAL;
        refresh();
    }

    private Component shapeLabel() {
        boolean on = AutomationConfig.get(this.minecraft).shaping;
        return I18n.c("toolkit.automation.shaping", I18n.s(on
                ? "toolkit.automation.state.on" : "toolkit.automation.state.off"));
    }

    private void startMine() {
        BlockFilter filter = filterFrom(this.mineId.getValue());
        if (filter == null) {
            setStatus(I18n.s("toolkit.automation.status.mine.badid"),
                    dev.toolkit.client.UiColors.LOCK);
            return;
        }
        int radius = clampInt(this.mineRadius.getValue(), 8, AutomationLimits.MAX_RADIUS);
        int count = clampInt(this.mineCount.getValue(), 1, AutomationLimits.MAX_COUNT);
        MineTask task = new MineTask(filter, radius, count,
                AutomationLimits.defaultMineDuration(radius, count));
        Task submitted = AutomationClient.requestStart(this.minecraft, task, this.owner);
        setStatus(I18n.s("toolkit.automation.status.mine.submitted",
                describeTask(submitted), I18n.s(submitted.status().key())),
                dev.toolkit.client.UiColors.OK);
        refresh();
    }

    private void startWalk() {
        double x;
        double y;
        double z;
        try {
            x = Double.parseDouble(this.walkX.getValue().trim());
            y = Double.parseDouble(this.walkYBox.getValue().trim());
            z = Double.parseDouble(this.walkZ.getValue().trim());
        } catch (NumberFormatException bad) {
            setStatus(I18n.s("toolkit.automation.status.walk.badcoord"),
                    dev.toolkit.client.UiColors.LOCK);
            return;
        }
        double distance = Math.hypot(x - this.minecraft.player.getX(), z - this.minecraft.player.getZ());
        WalkToTask task = new WalkToTask(x, y, z,
                AutomationLimits.defaultWalkDuration((int) Math.ceil(distance)));
        Task submitted = AutomationClient.requestStart(this.minecraft, task, this.owner);
        setStatus(I18n.s("toolkit.automation.status.walk.submitted",
                task.pathConfig().nodeBudget(), task.pathConfig().timeBudgetMs(),
                I18n.s(submitted.status().key())), dev.toolkit.client.UiColors.OK);
        refresh();
    }

    private void stop() {
        AutomationClient.stopEverything(this.minecraft);
        setStatus(I18n.s("toolkit.automation.status.stopped"),
                dev.toolkit.client.UiColors.LOCK);
        refresh();
    }

    private void clearKill() {
        AutomationClient.clearKillSwitch(this.minecraft);
        setStatus(I18n.s("toolkit.automation.status.cleared"),
                dev.toolkit.client.UiColors.WARN);
    }

    private void toggleShaping() {
        AutomationConfig config = AutomationConfig.get(this.minecraft);
        config.shaping = !config.shaping;
        config.save(this.minecraft);
        AutomationClient.queue(this.minecraft).setShaping(config.shaping);
        setStatus(I18n.s("toolkit.automation.status.shaping", I18n.s(config.shaping
                ? "toolkit.automation.state.on" : "toolkit.automation.state.off")),
                dev.toolkit.client.UiColors.NEUTRAL);
        refresh();
    }

    private void applyPhysics() {
        try {
            AutomationConfig config = AutomationConfig.get(this.minecraft);
            config.gravityPercent = clampDouble(this.gravity.getValue(), 0, -100, 500);
            config.frictionPercent = clampDouble(this.friction.getValue(), 0, -100, 500);
            config.airDragPercent = clampDouble(this.airDrag.getValue(), 0, -100, 500);
            config.stepHeightAdd = clampDouble(this.stepHeight.getValue(), 0, -0.6, 10);
            config.jumpStrengthAdd = clampDouble(this.jumpStrength.getValue(), 0, -0.42, 10);
            config.maxFallSpeed = clampDouble(this.maxFall.getValue(), 3.92, 0.1, 10);
            config.save(this.minecraft);
            PhysicsTuning.applyNow(this.minecraft);
            syncPhysicsBoxes();
            setStatus(I18n.s("toolkit.automation.status.physics.applied"),
                dev.toolkit.client.UiColors.OK);
        } catch (NumberFormatException bad) {
            setStatus(I18n.s("toolkit.automation.status.physics.bad"),
                dev.toolkit.client.UiColors.LOCK);
        }
    }

    private void resetPhysics() {
        PhysicsTuning.reset(this.minecraft);
        syncPhysicsBoxes();
        setStatus(I18n.s("toolkit.automation.status.physics.reset"),
                dev.toolkit.client.UiColors.NEUTRAL);
    }

    private void syncPhysicsBoxes() {
        if (this.gravity == null) {
            return;
        }
        AutomationConfig config = AutomationConfig.get(this.minecraft);
        this.gravity.setValue(trimNumber(config.gravityPercent));
        this.friction.setValue(trimNumber(config.frictionPercent));
        this.airDrag.setValue(trimNumber(config.airDragPercent));
        this.stepHeight.setValue(trimNumber(config.stepHeightAdd));
        this.jumpStrength.setValue(trimNumber(config.jumpStrengthAdd));
        this.maxFall.setValue(trimNumber(config.maxFallSpeed));
    }

    private void setStatus(String message, int color) {
        this.status = message;
        this.statusColor = color;
    }

    /** Wheel over the panel scrolls the measured flow when it does not fit. */
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        if (this.maxScroll <= 0 || x < 0 || x >= this.width
                || y < this.contentTop || y >= this.viewportBottom) {
            return false;
        }
        this.scroll = Math.max(0, Math.min(this.maxScroll,
                this.scroll - (int) Math.signum(scrollY) * 12));
        layout();
        return true;
    }

    public void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (++this.frames % 40 == 0) {
            refresh();
        }
        graphics.text(this.font, fit(I18n.s("toolkit.automation.header",
                        AutomationDisclosure.compactBadge(),
                        I18n.s(AutomationDisclosure.badge().key())), this.width - 20),
                10, this.headerY, dev.toolkit.client.UiColors.LOCK);
        graphics.text(this.font, fit(I18n.s("toolkit.automation.header.remote"),
                this.width - 20), 10, this.headerY + LINE,
                dev.toolkit.client.UiColors.WARN);

        // The pathfinding proof must be visible on the tab itself: the three most
        // recent walkTo runs with their node/replan/arrival numbers, or the named
        // failure reason (e.g. "target unreachable"), never just a silent timeout.
        List<PathLine> paths = pathLines();
        for (int i = 0; i < paths.size(); i++) {
            graphics.text(this.font, fit(I18n.s("toolkit.automation.path.line", i + 1,
                    paths.get(i).text()), this.width - 20),
                    10, this.headerY + (2 + i) * LINE, paths.get(i).color());
        }

        drawLabel(graphics, I18n.s("toolkit.automation.label.mine"), 10, this.mineY);
        drawLabel(graphics, I18n.s("toolkit.automation.label.walk"), 10, this.walkY);
        drawLabel(graphics, I18n.s("toolkit.automation.label.physics"), 10, this.physicsY);
        double clientGravity = PhysicsTuning.effective(this.minecraft,
                net.minecraft.world.entity.ai.attributes.Attributes.GRAVITY);
        int gravityWidth = this.width - this.physicsButtonsX - 10;
        if (gravityWidth > 60) {
            graphics.text(this.font, fit(I18n.s("toolkit.automation.gravity",
                            trimNumber(clientGravity)), gravityWidth),
                    this.physicsButtonsX, this.physicsButtonsY + 5,
                    dev.toolkit.client.UiColors.MUTED);
        }
        graphics.text(this.font, fit(I18n.s("toolkit.automation.physics.note",
                        AutomationDisclosure.physicsBadge().compact()), this.width - 20),
                10, this.noteY, dev.toolkit.client.UiColors.NEUTRAL);

        // The two disclosures must always be visible in this tab.
        graphics.text(this.font, fit(I18n.s("toolkit.automation.shaping.note"), this.width - 20),
                10, this.height - 34, dev.toolkit.client.UiColors.WARN);
        graphics.text(this.font, fit(I18n.s("toolkit.automation.lock.note"),
                this.width - 20), 10, this.height - 22,
                dev.toolkit.client.UiColors.MUTED);
        graphics.text(this.font, fit(this.status, this.width - 20), 10, this.height - 10,
                this.statusColor);
        if (this.maxScroll > 0) {
            graphics.text(this.font, I18n.s("toolkit.automation.scroll", this.scroll,
                    this.maxScroll), this.width - 80, this.height - 46,
                    dev.toolkit.client.UiColors.MUTED);
        }
    }

    /** Pixel-accurate ellipsis; the screen is measured in pixels, not characters. */
    private String fit(String text, int pixels) {
        if (text == null) {
            return "";
        }
        if (this.font.width(text) <= pixels) {
            return text;
        }
        String ellipsis = "...";
        for (int end = text.length(); end > 0; end--) {
            String candidate = text.substring(0, end) + ellipsis;
            if (this.font.width(candidate) <= pixels) {
                return candidate;
            }
        }
        return ellipsis;
    }

    private void drawLabel(GuiGraphicsExtractor graphics, String text, int x, int y) {
        graphics.text(this.font, text, x, y + 5, 0xFFB0B0B0);
    }

    /**
     * Machine-readable layout facts for the evidence report. {@code overlaps}
     * counts intersecting widget rectangles; {@code maxRight}/{@code maxBottom}
     * say whether anything is placed outside the logical screen.
     */
    public String layoutSummary() {
        int overlaps = 0;
        for (int i = 0; i < this.widgets.size(); i++) {
            AbstractWidget a = this.widgets.get(i);
            for (int j = i + 1; j < this.widgets.size(); j++) {
                AbstractWidget b = this.widgets.get(j);
                if (a.getX() < b.getX() + b.getWidth() && b.getX() < a.getX() + a.getWidth()
                        && a.getY() < b.getY() + b.getHeight() && b.getY() < a.getY() + a.getHeight()) {
                    overlaps++;
                }
            }
        }
        int maxRight = 0;
        for (AbstractWidget widget : this.widgets) {
            maxRight = Math.max(maxRight, widget.getX() + widget.getWidth());
        }
        return "automation{widgets=" + this.widgets.size() + ", headerY=" + this.headerY
                + ", mineY=" + this.mineY + ", walkY=" + this.walkY
                + ", stopY=" + this.stopY + ", physicsY=" + this.physicsY
                + ", physicsButtonsY=" + this.physicsButtonsY + ", jesusY=" + this.noteY
                + ", historyY=" + this.historyY + ", historyH=" + this.historyHeight
                + ", viewportBottom=" + this.viewportBottom + ", contentHeight="
                + this.contentHeight + ", scroll=" + this.scroll + ", maxScroll=" + this.maxScroll
                + ", widgetOverlaps=" + overlaps + ", maxRight=" + maxRight
                + ", screenWidth=" + this.width + "}";
    }

    private static BlockFilter filterFrom(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.contains("*")) {
            String token = value.replace("*", "").trim();
            return token.isEmpty() ? null : BlockFilter.contains(token);
        }
        return BlockFilter.exact(value);
    }

    private static int clampInt(String raw, int fallback, int max) {
        try {
            return Math.max(1, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (RuntimeException bad) {
            return fallback;
        }
    }

    private static double clampDouble(String raw, double fallback, double min, double max) {
        try {
            return Math.max(min, Math.min(max, Double.parseDouble(raw.trim())));
        } catch (RuntimeException bad) {
            return fallback;
        }
    }

    private static String trimNumber(double value) {
        if (Math.abs(value - Math.rint(value)) < 1.0E-6) {
            return String.valueOf((long) Math.rint(value));
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String fmtCoord(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static String trim(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, Math.max(0, max - 3)) + "...";
    }
}
