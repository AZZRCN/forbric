package dev.toolkit.client;

import dev.toolkit.core.snapshot.Snapshot;
import dev.toolkit.core.snapshot.SnapshotDiff;
import dev.toolkit.core.snapshot.SnapshotRegion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The Snapshot tab: list snapshots (size, region, timestamp, block/entity
 * counts) and Snapshot / Restore / Diff.
 *
 * <p>Restore is a two-step action. The first click runs the read-only precheck
 * and a diff against the live region, then shows exactly what would be
 * overwritten (changed blocks / block entities / entities, and the totals) with
 * a 60-second confirm window. Only the second click calls
 * {@link SnapshotService#restore} with {@code confirmed=true}. The service takes
 * the automatic pre-restore snapshot itself, so the confirmation cannot skip it.
 *
 * <p>All game-state work runs on the integrated server thread; the widget
 * callbacks only schedule it. The tab never writes a save file. The confirmation
 * text is built from the measured diff and translated, so a Chinese player sees
 * the same unambiguous "what will be overwritten" statement.
 */
public final class SnapshotTab {

    private static final long CONFIRM_WINDOW_MS = 60_000L;

    private final Screen owner;
    private final Minecraft minecraft;
    private final Font font;
    private final List<AbstractWidget> widgets = new ArrayList<>();

    private RowListWidget list;
    private EditBox chunkRadius;
    private EditBox yHalf;
    private Button restoreButton;
    private Button confirmButton;
    private Button cancelButton;
    private Button diffButton;
    private int width;
    private int height;
    private int contentTop = 26;
    private int listTop;
    private int listBottom;
    private int buttonsY;
    private String status = I18n.s("toolkit.snapshot.status.default");
    private int statusColor = UiColors.NEUTRAL;
    private String detail = I18n.s("toolkit.snapshot.detail.default");
    private SnapshotService.Entry selected;
    private Snapshot pending;
    private String pendingSummary = "";
    private long pendingExpiresAt;
    private String lastDiff = "";

    public SnapshotTab(Screen owner, Minecraft minecraft) {
        this.owner = owner;
        this.minecraft = minecraft;
        this.font = minecraft.font;
    }

    public List<AbstractWidget> widgets() {
        return this.widgets;
    }

    /**
     * Tab visibility that respects the two-step restore: Confirm/Cancel are only
     * shown while a restore is pending, not merely because the tab is open.
     * Blindly setting every widget visible made the tab offer a confirmation for
     * a restore that had not been requested.
     */
    public void applyVisibility(boolean visible) {
        for (AbstractWidget widget : this.widgets) {
            widget.visible = visible;
        }
        if (visible) {
            boolean pendingRestore = this.pending != null;
            this.confirmButton.visible = pendingRestore;
            this.cancelButton.visible = pendingRestore;
            this.restoreButton.active = !pendingRestore;
            this.diffButton.active = !pendingRestore;
        }
    }

    public void init(Consumer<AbstractWidget> add, int width, int height) {
        init(add, width, height, 26);
    }

    /**
     * Measured layout: the header controls are one row at {@code contentTop}, the
     * two informative lines sit under it, the list takes the space that is left,
     * and the restore buttons + status lines occupy measured rows at the bottom.
     * Nothing is placed at a fixed offset that can collide with a header.
     */
    public void init(Consumer<AbstractWidget> add, int width, int height, int contentTop) {
        this.width = width;
        this.height = height;
        this.contentTop = contentTop;
        this.widgets.clear();

        int top = contentTop + 2;
        // Opaque content panel added first, so it paints over any widget another
        // tab left visible while this tab's own widgets paint on top.
        add(add, new ContentPanel(4, contentTop, width - 8,
                Math.max(20, height - 70 - contentTop)));
        this.chunkRadius = add(add, box(10, top, 40, 18, Integer.toString(
                SnapshotRegion.DEFAULT_CHUNK_RADIUS)));
        this.yHalf = add(add, box(54, top, 40, 18, Integer.toString(
                SnapshotRegion.DEFAULT_Y_HALF)));
        add(add, Button.builder(I18n.c("toolkit.snapshot.button.snapshot"),
                button -> takeSnapshot()).bounds(98, top, 90, 18).build());
        this.diffButton = add(add, Button.builder(I18n.c("toolkit.snapshot.button.diff"),
                button -> showDiff()).bounds(192, top, 70, 18).build());
        add(add, Button.builder(I18n.c("toolkit.snapshot.button.rescan"),
                button -> refresh()).bounds(266, top, 70, 18).build());

        this.listTop = top + 44;
        this.listBottom = height - 76;
        int listHeight = Math.max(16, this.listBottom - this.listTop);
        this.list = add(add, new RowListWidget(10, this.listTop, width - 20, listHeight,
                this.font));
        this.list.setOnSelect(this::onSelect);
        this.list.setOnActivate(row -> showDiff());
        this.list.setColorResolver(row -> row.payload() instanceof SnapshotService.Entry entry
                ? (entry.snapshot() == null ? UiColors.NO_DATA : UiColors.NEUTRAL)
                : UiColors.NEUTRAL);

        this.buttonsY = height - 64;
        this.restoreButton = add(add, Button.builder(I18n.c("toolkit.snapshot.button.restore"),
                button -> prepareRestore()).bounds(10, this.buttonsY, 90, 18).build());
        this.confirmButton = add(add, Button.builder(I18n.c("toolkit.snapshot.button.confirm"),
                button -> confirmRestore()).bounds(104, this.buttonsY, 130, 18).build());
        this.cancelButton = add(add, Button.builder(I18n.c("toolkit.snapshot.button.cancel"),
                button -> cancelRestore()).bounds(238, this.buttonsY, 70, 18).build());
        this.confirmButton.visible = false;
        this.cancelButton.visible = false;

        refresh();
    }

    /** Registers a widget with the screen AND records it for per-tab visibility. */
    private <T extends AbstractWidget> T add(Consumer<AbstractWidget> add, T widget) {
        add.accept(widget);
        this.widgets.add(widget);
        return widget;
    }

    /** Fills the tab content area so another tab's stray widgets cannot show through. */
    private static final class ContentPanel extends AbstractWidget {
        ContentPanel(int x, int y, int width, int height) {
            super(x, y, width, height, Component.empty());
        }

        @Override
        protected void updateWidgetNarration(
                net.minecraft.client.gui.narration.NarrationElementOutput output) {
            this.defaultButtonNarrationText(output);
        }

        @Override
        protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX,
                int mouseY, float partialTick) {
            graphics.fill(this.getX(), this.getY(), this.getX() + this.getWidth(),
                    this.getY() + this.getHeight(), 0xF0101014);
        }
    }

    private static EditBox box(int x, int y, int width, int height, String value) {
        EditBox box = new EditBox(Minecraft.getInstance().font, x, y, width, height,
                Component.literal(value));
        box.setMaxLength(16);
        box.setValue(value);
        return box;
    }

    // ------------------------------------------------------------------ actions

    public void refresh() {
        List<SnapshotService.Entry> entries = SnapshotService.list(this.minecraft);
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (SnapshotService.Entry entry : entries) {
            rows.add(new RowListWidget.Row(entry.label(), entry, 0, entry.snapshot() == null));
        }
        this.list.setRows(rows);
        if (this.selected != null) {
            this.selected = entries.stream()
                    .filter(entry -> entry.path().equals(this.selected.path()))
                    .findFirst().orElse(null);
        }
        if (this.selected == null && !entries.isEmpty()) {
            this.selected = entries.get(0);
        }
        if (this.selected != null) {
            this.detail = this.selected.detail();
        }
        this.status = entries.isEmpty()
                ? I18n.s("toolkit.snapshot.status.empty")
                : I18n.s("toolkit.snapshot.status.count", entries.size());
    }

    private void onSelect(RowListWidget.Row row) {
        if (row.payload() instanceof SnapshotService.Entry entry) {
            this.selected = entry;
            this.detail = entry.detail();
            if (entry.snapshot() == null) {
                this.status = I18n.s("toolkit.snapshot.status.unreadable", entry.error());
                this.statusColor = UiColors.LOCK;
            } else {
                this.status = I18n.s("toolkit.snapshot.status.selected", entry.snapshot().id);
                this.statusColor = UiColors.NEUTRAL;
            }
            cancelRestoreSilently();
        }
    }

    private Snapshot selectedSnapshot() {
        return this.selected == null ? null : this.selected.snapshot();
    }

    private void takeSnapshot() {
        if (this.minecraft.getSingleplayerServer() == null || this.minecraft.player == null
                || this.minecraft.level == null) {
            this.status = I18n.s("toolkit.snapshot.status.need.world.snapshot");
            this.statusColor = UiColors.LOCK;
            return;
        }
        int radius = parseInt(this.chunkRadius.getValue(), SnapshotRegion.DEFAULT_CHUNK_RADIUS);
        int half = parseInt(this.yHalf.getValue(), SnapshotRegion.DEFAULT_Y_HALF);
        var player = this.minecraft.player;
        int worldMinY = this.minecraft.level.getMinY();
        int worldMaxY = this.minecraft.level.getMaxY();
        this.status = I18n.s("toolkit.snapshot.status.capturing");
        this.statusColor = UiColors.WARN;
        this.minecraft.getSingleplayerServer().execute(() -> {
            try {
                SnapshotRegion region = SnapshotRegion.around(player.blockPosition().getX(),
                        player.blockPosition().getY(), player.blockPosition().getZ(), radius, half,
                        worldMinY, worldMaxY);
                Snapshot snapshot = SnapshotService.capture(this.minecraft, region,
                        SnapshotService.KIND_MANUAL, I18n.s("toolkit.snapshot.note.ui"));
                Path path = SnapshotService.write(this.minecraft, snapshot);
                long bytes = java.nio.file.Files.size(path);
                System.out.println("[ToolkitSnapshot] CAPTURE id=" + snapshot.id + " bytes=" + bytes
                        + " region=" + region.describe() + " blocks=" + snapshot.blockCount
                        + " blockEntities=" + snapshot.blockEntities.size()
                        + " entities=" + snapshot.entityCount + " path=" + path);
                this.pending = null;
                this.minecraft.execute(() -> {
                    this.status = I18n.s("toolkit.snapshot.status.written", snapshot.id,
                            SnapshotService.humanBytes(bytes), snapshot.blockCount,
                            snapshot.blockEntities.size(), snapshot.entityCount);
                    this.statusColor = UiColors.OK;
                    refresh();
                });
            } catch (Throwable failure) {
                this.minecraft.execute(() -> {
                    this.status = I18n.s("toolkit.snapshot.status.capture.failed", message(failure));
                    this.statusColor = UiColors.LOCK;
                });
                System.out.println("[ToolkitSnapshot] CAPTURE-FAIL " + message(failure));
            }
        });
    }

    private void showDiff() {
        Snapshot snapshot = selectedSnapshot();
        if (snapshot == null) {
            this.status = I18n.s("toolkit.snapshot.status.select.first");
            this.statusColor = UiColors.WARN;
            return;
        }
        if (this.minecraft.getSingleplayerServer() == null) {
            this.status = I18n.s("toolkit.snapshot.status.need.world");
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.status = I18n.s("toolkit.snapshot.status.diffing", snapshot.id);
        this.statusColor = UiColors.WARN;
        this.minecraft.getSingleplayerServer().execute(() -> {
            try {
                SnapshotDiff.Result result = SnapshotService.diff(this.minecraft, snapshot);
                this.minecraft.execute(() -> {
                    this.lastDiff = diffSummary(result);
                    this.status = I18n.s("toolkit.snapshot.status.diff", diffSummary(result));
                    this.statusColor = result.equal() ? UiColors.OK : UiColors.WARN;
                });
                System.out.println("[ToolkitSnapshot] DIFF id=" + snapshot.id + " equal="
                        + result.equal() + " " + result.summary());
                for (String sample : result.samples()) {
                    System.out.println("[ToolkitSnapshot] DIFF-SAMPLE " + sample);
                }
            } catch (Throwable failure) {
                this.minecraft.execute(() -> {
                    this.status = I18n.s("toolkit.snapshot.status.diff.failed", message(failure));
                    this.statusColor = UiColors.LOCK;
                });
            }
        });
    }

    /**
     * Step 1 of restore: read-only precheck + diff, then show the confirmation.
     * Nothing is overwritten here.
     */
    private void prepareRestore() {
        Snapshot snapshot = selectedSnapshot();
        if (snapshot == null) {
            this.status = I18n.s("toolkit.snapshot.status.select.first");
            this.statusColor = UiColors.WARN;
            return;
        }
        if (this.minecraft.getSingleplayerServer() == null) {
            this.status = I18n.s("toolkit.snapshot.status.need.world.restore");
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.status = I18n.s("toolkit.snapshot.status.checking", snapshot.id);
        this.statusColor = UiColors.WARN;
        this.minecraft.getSingleplayerServer().execute(() -> {
            try {
                var precheck = SnapshotService.precheck(this.minecraft, snapshot, true);
                if (!precheck.ok()) {
                    this.minecraft.execute(() -> {
                        this.status = I18n.s("toolkit.snapshot.status.refused",
                                precheck.refusalCode(), refusalText(precheck.refusalCode(),
                                        precheck.refusal()));
                        this.statusColor = UiColors.LOCK;
                    });
                    System.out.println("[ToolkitSnapshot] RESTORE-REFUSED id=" + snapshot.id + " "
                            + precheck.refusalCode() + ": " + precheck.refusal());
                    return;
                }
                SnapshotDiff.Result diff = SnapshotService.diff(this.minecraft, snapshot);
                this.minecraft.execute(() -> beginConfirm(snapshot, diff));
            } catch (Throwable failure) {
                this.minecraft.execute(() -> {
                    this.status = I18n.s("toolkit.snapshot.status.restore.failed", message(failure));
                    this.statusColor = UiColors.LOCK;
                });
                System.out.println("[ToolkitSnapshot] RESTORE-PRECHECK-FAIL " + message(failure));
            }
        });
    }

    private void beginConfirm(Snapshot snapshot, SnapshotDiff.Result diff) {
        this.pending = snapshot;
        this.pendingExpiresAt = System.currentTimeMillis() + CONFIRM_WINDOW_MS;
        this.pendingSummary = I18n.s("toolkit.snapshot.confirm.summary", snapshot.id,
                snapshot.kind, diff.blocksCompared(), diff.blocksChanged(),
                diff.blockEntitiesCompared(), diff.blockEntitiesChanged(),
                diff.entitiesCompared(), diff.entitiesChanged(), diff.entitiesAdded(),
                diff.entitiesRemoved());
        this.status = this.pendingSummary;
        this.statusColor = UiColors.WARN;
        this.confirmButton.visible = true;
        this.cancelButton.visible = true;
        this.restoreButton.active = false;
        this.diffButton.active = false;
    }

    /** Step 2: the only path that writes. */
    private void confirmRestore() {
        Snapshot snapshot = this.pending;
        if (snapshot == null) {
            return;
        }
        if (System.currentTimeMillis() > this.pendingExpiresAt) {
            cancelRestore();
            this.status = I18n.s("toolkit.snapshot.status.expired");
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.confirmButton.visible = false;
        this.cancelButton.visible = false;
        this.restoreButton.active = true;
        this.diffButton.active = true;
        this.pending = null;
        this.status = I18n.s("toolkit.snapshot.status.restoring", snapshot.id);
        this.statusColor = UiColors.WARN;
        this.minecraft.getSingleplayerServer().execute(() -> {
            try {
                var result = SnapshotService.restore(this.minecraft, snapshot, true, true);
                this.minecraft.execute(() -> {
                    this.status = I18n.s(result.exact()
                            ? "toolkit.snapshot.status.restored"
                            : "toolkit.snapshot.status.restored.partial",
                            restoreSummary(result));
                    this.statusColor = result.exact() ? UiColors.OK : UiColors.WARN;
                    refresh();
                });
                System.out.println("[ToolkitSnapshot] RESTORE-UI id=" + snapshot.id + " exact="
                        + result.exact() + " " + result.summary());
                for (String sample : result.samples()) {
                    System.out.println("[ToolkitSnapshot] RESTORE-SAMPLE " + sample);
                }
            } catch (Throwable failure) {
                this.minecraft.execute(() -> {
                    this.status = I18n.s("toolkit.snapshot.status.restore.failed", message(failure));
                    this.statusColor = UiColors.LOCK;
                });
                System.out.println("[ToolkitSnapshot] RESTORE-FAIL " + message(failure));
            }
        });
    }

    private void cancelRestore() {
        this.pending = null;
        this.pendingSummary = "";
        this.status = I18n.s("toolkit.snapshot.status.cancelled");
        this.statusColor = UiColors.NEUTRAL;
        this.confirmButton.visible = false;
        this.cancelButton.visible = false;
        this.restoreButton.active = true;
        this.diffButton.active = true;
    }

    private void cancelRestoreSilently() {
        this.pending = null;
        this.pendingSummary = "";
        this.confirmButton.visible = false;
        this.cancelButton.visible = false;
        this.restoreButton.active = true;
        this.diffButton.active = true;
    }

    // ------------------------------------------------------- translated summaries

    /** The measured diff, stated in the player's language (counts are never dropped). */
    private static String diffSummary(SnapshotDiff.Result result) {
        return I18n.s("toolkit.snapshot.diff.summary", result.blocksChanged(),
                result.blocksUnchanged(), result.blocksCompared(), result.blockEntitiesChanged(),
                result.blockEntitiesUnchanged(), result.blockEntitiesCompared(),
                result.entitiesChanged(), result.entitiesAdded(), result.entitiesRemoved(),
                result.entitiesUnchanged(), result.entitiesCompared());
    }

    /** The restore outcome, stated in the player's language (counts are never dropped). */
    private static String restoreSummary(SnapshotService.RestoreResult result) {
        return I18n.s("toolkit.snapshot.restore.summary.full", result.blocksChanged(),
                result.blocksUnchanged(), result.blocksFailed(), result.blocksCompared(),
                result.blockEntitiesChanged(), result.blockEntitiesUnchanged(),
                result.blockEntitiesFailed(), result.blockEntitiesCompared(),
                result.entitiesChanged(), result.entitiesAdded(), result.entitiesRemoved(),
                result.entitiesFailed(), result.entitiesUnchanged(), result.entitiesCompared(),
                result.preSnapshotId());
    }

    /**
     * A refusal code gets a translated explanation; the raw service message is
     * kept after it so a technical reader can still see the exact values.
     */
    static String refusalText(String code, String raw) {
        return I18n.s("toolkit.snapshot.refusal.line",
                I18n.s("toolkit.snapshot.refusal." + code), raw);
    }

    // ------------------------------------------------------------------ render

    public void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (this.pending != null && System.currentTimeMillis() > this.pendingExpiresAt) {
            cancelRestore();
            this.status = I18n.s("toolkit.snapshot.status.expired");
            this.statusColor = UiColors.LOCK;
        }
        int top = this.contentTop + 2;
        graphics.text(this.font, trim(I18n.s("toolkit.snapshot.info.cap",
                SnapshotRegion.MAX_CHUNK_SPAN, SnapshotRegion.MAX_CHUNK_SPAN,
                SnapshotRegion.MAX_VOLUME), this.width - 20),
                10, top + 24, UiColors.MUTED);
        graphics.text(this.font, trim(I18n.s("toolkit.snapshot.info.band"), this.width - 20),
                10, top + 34, UiColors.MUTED);
        // The bottom block is measured from the bottom: status, detail, diff/pending.
        if (this.pending != null) {
            long seconds = Math.max(0, (this.pendingExpiresAt - System.currentTimeMillis()) / 1000);
            graphics.text(this.font,
                    trim(I18n.s("toolkit.snapshot.pending", this.pending.id, seconds),
                            this.width - 24),
                    10, this.height - 54, UiColors.WARN);
            // The overwrite confirmation is long in every language; it is wrapped over
            // three measured lines instead of being ellipsized, because a truncated
            // confirmation would not state what will be overwritten.
            wrapped(graphics, this.pendingSummary, 10, this.height - 44,
                    this.width - 24, UiColors.WARN, 3);
            return;
        }
        graphics.text(this.font, trim(this.status, this.width - 24), 10, this.height - 42,
                this.statusColor);
        graphics.text(this.font, trim(this.detail, this.width - 24), 10, this.height - 32,
                UiColors.NEUTRAL);
        if (!this.lastDiff.isBlank()) {
            graphics.text(this.font, trim(I18n.s("toolkit.snapshot.lastdiff", this.lastDiff),
                    this.width - 24), 10, this.height - 22, UiColors.MOD);
        }
    }

    /**
     * Wraps text in pixels (word-aware for English, character-aware for Chinese)
     * and returns the number of lines drawn, bounded by {@code maxLines}.
     */
    private int wrapped(GuiGraphicsExtractor graphics, String text, int x, int y, int width,
            int color, int maxLines) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        StringBuilder line = new StringBuilder();
        int lineWidth = 0;
        int drawn = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            int chWidth = this.font.width(String.valueOf(ch));
            if (lineWidth + chWidth > width && line.length() > 0) {
                int breakAt = line.lastIndexOf(" ");
                if (breakAt > line.length() / 2) {
                    String rest = line.substring(breakAt + 1);
                    graphics.text(this.font, line.substring(0, breakAt), x, y + drawn * 10, color);
                    drawn++;
                    line.setLength(0);
                    line.append(rest);
                    lineWidth = this.font.width(line.toString());
                } else {
                    graphics.text(this.font, line.toString(), x, y + drawn * 10, color);
                    drawn++;
                    line.setLength(0);
                    lineWidth = 0;
                }
                if (drawn >= maxLines) {
                    return drawn;
                }
            }
            line.append(ch);
            lineWidth += chWidth;
        }
        if (line.length() > 0 && drawn < maxLines) {
            graphics.text(this.font, line.toString(), x, y + drawn * 10, color);
            drawn++;
        }
        return drawn;
    }

    /**
     * Measured layout facts for the evidence report: the list box, the button row
     * and the lowest info line, so "no overlap" is checkable from numbers.
     */
    public String layoutSummary() {
        int overlaps = 0;
        for (int i = 0; i < this.widgets.size(); i++) {
            AbstractWidget a = this.widgets.get(i);
            if (a instanceof ContentPanel) {
                continue;
            }
            for (int j = i + 1; j < this.widgets.size(); j++) {
                AbstractWidget b = this.widgets.get(j);
                if (b instanceof ContentPanel) {
                    continue;
                }
                if (a.getX() < b.getX() + b.getWidth() && b.getX() < a.getX() + a.getWidth()
                        && a.getY() < b.getY() + b.getHeight()
                        && b.getY() < a.getY() + a.getHeight()) {
                    overlaps++;
                }
            }
        }
        return "snapshot{listTop=" + this.listTop + ", listBottom=" + this.listBottom
                + ", buttonsY=" + this.buttonsY + ", infoTop=" + (this.contentTop + 26)
                + ", statusY=" + (this.height - 42) + ", widgetOverlaps=" + overlaps
                + ", screenWidth=" + this.width + "}";
    }
    private String trim(String text, int width) {
        if (text == null) {
            return "";
        }
        if (this.font.width(text) <= width) {
            return text;
        }
        String ellipsis = "...";
        for (int end = text.length(); end > 0; end--) {
            String candidate = text.substring(0, end) + ellipsis;
            if (this.font.width(candidate) <= width) {
                return candidate;
            }
        }
        return ellipsis;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (RuntimeException bad) {
            return fallback;
        }
    }

    private static String message(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    /**
     * Evidence hook: runs the real two-step restore precheck/diff and leaves the
     * confirmation on screen, so the screenshot proves the confirmation text a
     * player actually sees (including the automatic pre-restore sentence).
     */
    public void prepareRestoreForEvidence() {
        prepareRestore();
    }

    /** The evidence screenshot opens the tab on a real snapshot, so the row is populated. */
    public void selectForEvidence(String snapshotId) {
        refresh();
        if (snapshotId == null || this.list == null) {
            return;
        }
        for (RowListWidget.Row row : this.list.rows()) {
            if (row.payload() instanceof SnapshotService.Entry entry && entry.snapshot() != null
                    && entry.snapshot().id.equals(snapshotId)) {
                this.selected = entry;
                this.detail = entry.detail();
                break;
            }
        }
        // Scroll to the bottom so the oldest (manual) row is visible; the list has
        // no public selection setter, but it does handle scroll events.
        for (int i = 0; i < 20; i++) {
            this.list.mouseScrolled(this.list.getX() + 5, this.list.getY() + 5, 0, -1);
        }
    }
}
