package dev.toolkit.client.surgery;

import dev.toolkit.client.I18n;
import dev.toolkit.client.IndexService;
import dev.toolkit.client.RowListWidget;
import dev.toolkit.client.UiColors;
import dev.toolkit.core.surgery.MethodRef;
import dev.toolkit.core.surgery.SurgeryEntry;
import dev.toolkit.core.surgery.SurgeryMode;
import dev.toolkit.core.surgery.SurgeryProblem;
import dev.toolkit.core.surgery.SurgeryProfile;
import dev.toolkit.core.surgery.SurgeryRefusal;
import dev.toolkit.core.surgery.SurgeryTarget;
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
 * The Surgery tab: pick a class + method (by exact descriptor) and a mode, stage
 * it into the local profile, and read the truth about when it applies.
 *
 * <p>This tab is a debug/experiment surface, not a durability feature. The red
 * warning is always on screen; the confirmation names the exact
 * {@code owner#method(descriptor)} being disabled; the success status is grey and
 * says <b>next launch</b>, never "applied". There is no Apply-now button because
 * this host exposes no retransform path the toolkit can reach honestly.
 *
 * <p>Matching is never done by substring: the picker rows come from real class
 * bytes (so they carry a real descriptor), and the transform layer keys on the
 * exact owner/name/descriptor triple.
 */
public final class SurgeryTab {

    private static final long CONFIRM_WINDOW_MS = 60_000L;
    private static final int MAX_RESULTS = 80;

    private final Screen owner;
    private final Minecraft minecraft;
    private final Font font;
    private final List<AbstractWidget> widgets = new ArrayList<>();

    private RowListWidget results;
    private RowListWidget entries;
    private EditBox search;
    private EditBox constant;
    private EditBox exception;
    private EditBox message;
    private Button findButton;
    private Button modeButton;
    private Button stageButton;
    private Button confirmButton;
    private Button cancelButton;
    private Button revertButton;
    private Button validateButton;
    private Button reloadButton;

    private int width;
    private int height;
    private int contentTop = 26;
    private int searchY;
    private int listTop;
    private int modeY;
    private int valueY;
    private int profileTop;
    private int profileHeight = 42;
    private int buttonsY;
    private int statusY;

    private MethodRef selected;
    private SurgeryEntry selectedEntry;
    private SurgeryMode mode = SurgeryMode.NOOP;
    private SurgeryEntry pending;
    private long pendingExpiresAt;
    private String status = I18n.s("toolkit.surgery.status.ready");
    private int statusColor = UiColors.NEUTRAL;
    private List<SurgeryProblem> problems = List.of();
    private String notice = I18n.s("toolkit.surgery.retransform.unavailable");

    public SurgeryTab(Screen owner, Minecraft minecraft) {
        this.owner = owner;
        this.minecraft = minecraft;
        this.font = minecraft.font;
    }

    public List<AbstractWidget> widgets() {
        return this.widgets;
    }

    /** Per-tab visibility plus the staged-confirmation state. */
    public void applyVisibility(boolean visible) {
        for (AbstractWidget widget : this.widgets) {
            widget.visible = visible;
        }
        if (!visible) {
            return;
        }
        boolean confirming = this.pending != null;
        this.stageButton.visible = !confirming;
        this.revertButton.visible = !confirming;
        this.validateButton.visible = !confirming;
        this.reloadButton.visible = !confirming;
        this.confirmButton.visible = confirming;
        this.cancelButton.visible = confirming;
        this.modeButton.visible = !confirming;
        this.constant.visible = !confirming && this.mode == SurgeryMode.CONSTANT;
        this.exception.visible = !confirming && this.mode == SurgeryMode.THROW;
        this.message.visible = !confirming && this.mode == SurgeryMode.THROW;
        this.stageButton.active = this.selected != null;
        this.revertButton.active = this.selectedEntry != null;
    }

    public void init(Consumer<AbstractWidget> add, int width, int height, int contentTop) {
        this.width = width;
        this.height = height;
        this.contentTop = contentTop;
        this.widgets.clear();

        int top = contentTop + 2;
        int warningHeight = warningLines() * 10 + 4;
        this.searchY = top + warningHeight;
        this.listTop = this.searchY + 22;
        this.buttonsY = height - 30;
        this.statusY = height - 18;
        // Short logical heights (GUI scale 3, or the two-row chrome fallback) get a
        // shorter profile list so the result list, mode row and buttons still do
        // not overlap; every widget is still measured from contentTop.
        this.profileHeight = height < 300 ? 24 : 42;
        this.profileTop = this.buttonsY - this.profileHeight - 4;
        this.modeY = this.profileTop - 26;
        this.valueY = this.modeY - 22;
        int resultsHeight = Math.max(24, this.valueY - 4 - this.listTop);

        add(add, new ContentPanel(4, contentTop, width - 8, Math.max(20, height - 58 - contentTop)));

        this.search = add(add, box(10, this.searchY, Math.max(60, width - 72), 18,
                "toolkit.surgery.search.hint"));
        this.search.setMaxLength(160);
        this.findButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.find"),
                button -> runSearch()).bounds(width - 58, this.searchY, 48, 18).build());

        this.results = add(add, new RowListWidget(10, this.listTop, width - 20, resultsHeight,
                this.font));
        this.results.setOnSelect(this::onResultSelected);
        this.results.setOnActivate(row -> beginStage());

        this.modeButton = add(add, Button.builder(modeLabel(), button -> cycleMode())
                .bounds(10, this.modeY, 100, 18).build());
        this.constant = add(add, box(114, this.modeY, Math.max(40, width - 124), 18,
                "toolkit.surgery.field.constant.hint"));
        this.constant.setMaxLength(200);
        this.constant.setValue("0");
        int exceptionWidth = Math.max(60, (width - 28) * 45 / 100);
        this.exception = add(add, box(10, this.valueY, exceptionWidth, 18,
                "toolkit.surgery.field.exception.hint"));
        this.exception.setMaxLength(300);
        this.exception.setValue(SurgeryEntry.DEFAULT_EXCEPTION);
        this.message = add(add, box(14 + exceptionWidth, this.valueY,
                Math.max(50, width - 24 - exceptionWidth), 18,
                "toolkit.surgery.field.message.hint"));
        this.message.setMaxLength(500);

        this.stageButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.stage"),
                button -> beginStage()).bounds(10, this.buttonsY, 90, 18).build());
        this.revertButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.revert"),
                button -> revertSelected()).bounds(104, this.buttonsY, 80, 18).build());
        this.validateButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.validate"),
                button -> validateProfile()).bounds(188, this.buttonsY, 80, 18).build());
        this.reloadButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.reload"),
                button -> refresh()).bounds(272, this.buttonsY, 70, 18).build());

        this.confirmButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.confirm"),
                button -> confirmStage()).bounds(10, this.buttonsY, 170, 18).build());
        this.cancelButton = add(add, Button.builder(I18n.c("toolkit.surgery.button.cancel"),
                button -> cancelStage()).bounds(184, this.buttonsY, 70, 18).build());
        this.confirmButton.visible = false;
        this.cancelButton.visible = false;

        this.entries = add(add, new RowListWidget(10, this.profileTop, width - 20,
                this.profileHeight, this.font));
        this.entries.setOnSelect(this::onEntrySelected);
        this.entries.setColorResolver(row -> {
            if (row.payload() instanceof SurgeryEntry entry) {
                return entry.effectiveMode().active() ? UiColors.NO_DATA : UiColors.MUTED;
            }
            return UiColors.NEUTRAL;
        });

        refresh();
        applyVisibility(true);
    }

    /** Registers a widget with the screen AND records it for per-tab visibility. */
    private <T extends AbstractWidget> T add(Consumer<AbstractWidget> add, T widget) {
        add.accept(widget);
        this.widgets.add(widget);
        return widget;
    }

    private static EditBox box(int x, int y, int width, int height, String hintKey) {
        EditBox box = new EditBox(Minecraft.getInstance().font, x, y, width, height,
                I18n.c(hintKey));
        return box;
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

    // ------------------------------------------------------------------ actions

    public void refresh() {
        SurgeryProfile.Loaded loaded = SurgeryService.load(this.minecraft);
        this.problems = loaded.problems();
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (SurgeryEntry entry : loaded.profile().entries()) {
            rows.add(new RowListWidget.Row(entryLine(entry), entry, 0, false));
        }
        this.entries.setRows(rows);
        if (this.selectedEntry != null) {
            this.selectedEntry = loaded.profile().find(this.selectedEntry.key());
        }
        if (this.selectedEntry == null && !loaded.profile().entries().isEmpty()) {
            this.selectedEntry = loaded.profile().entries().get(0);
        }
        if (this.problems.isEmpty()) {
            this.status = loaded.profile().size() == 0
                    ? I18n.s("toolkit.surgery.status.profile.empty")
                    : I18n.s("toolkit.surgery.status.profile",
                            loaded.profile().size(), loaded.profile().activeCount());
            this.statusColor = loaded.profile().activeCount() == 0
                    ? UiColors.NO_DATA : UiColors.NO_DATA;
        } else {
            SurgeryProblem first = this.problems.get(0);
            this.status = refusalLine(first);
            this.statusColor = UiColors.LOCK;
        }
        this.notice = I18n.s("toolkit.surgery.retransform.unavailable");
        applyVisibility(true);
    }

    private static String entryLine(SurgeryEntry entry) {
        return I18n.s("toolkit.surgery.entry.line",
                I18n.s("toolkit.surgery.mode." + entry.effectiveMode().id()),
                entry.key());
    }

    private void runSearch() {
        if (IndexService.discovery() == null) {
            IndexService.ensureBuilding();
            this.status = I18n.s("toolkit.surgery.status.index.building");
            this.statusColor = UiColors.WARN;
            return;
        }
        List<MethodRef> refs = SurgeryService.search(this.search.getValue(), MAX_RESULTS);
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (MethodRef ref : refs) {
            rows.add(new RowListWidget.Row(ref.display(), ref, 0, false));
        }
        this.results.setRows(rows);
        this.results.clearSelection();
        this.selected = null;
        this.stageButton.active = false;
        if (refs.isEmpty()) {
            this.status = I18n.s("toolkit.surgery.status.no.results", this.search.getValue());
            this.statusColor = UiColors.WARN;
        } else {
            this.status = I18n.s("toolkit.surgery.status.results", refs.size());
            this.statusColor = UiColors.NEUTRAL;
        }
        System.out.println("[ToolkitSurgery] SEARCH query=" + this.search.getValue()
                + " results=" + refs.size());
    }

    private void onResultSelected(RowListWidget.Row row) {
        if (row.payload() instanceof MethodRef ref) {
            this.selected = ref;
            this.stageButton.active = true;
            this.notice = I18n.s("toolkit.surgery.selected", ref.display());
            this.status = ref.patchable()
                    ? I18n.s("toolkit.surgery.status.selected", ref.display())
                    : I18n.s("toolkit.surgery.status.not.patchable", ref.display());
            this.statusColor = ref.patchable() ? UiColors.NEUTRAL : UiColors.LOCK;
        }
    }

    private void cycleMode() {
        this.mode = switch (this.mode) {
            case NOOP -> SurgeryMode.CONSTANT;
            case CONSTANT -> SurgeryMode.THROW;
            case THROW -> SurgeryMode.SKIP;
            case SKIP -> SurgeryMode.NOOP;
        };
        this.modeButton.setMessage(modeLabel());
        applyVisibility(true);
    }

    private Component modeLabel() {
        return I18n.c("toolkit.surgery.mode.label",
                I18n.s("toolkit.surgery.mode." + this.mode.id()));
    }

    private void beginStage() {
        if (this.selected == null) {
            this.status = I18n.s("toolkit.surgery.status.select.first");
            this.statusColor = UiColors.WARN;
            return;
        }
        SurgeryEntry entry = new SurgeryEntry(this.selected.target(), this.mode,
                this.constant.getValue(), this.exception.getValue(), this.message.getValue(), true);
        SurgeryRefusal entryRefusal = entry.check();
        if (entryRefusal != null) {
            this.status = I18n.s("toolkit.surgery.status.refused",
                    I18n.s(entryRefusal.key()), entry.key());
            this.statusColor = UiColors.LOCK;
            return;
        }
        SurgeryProblem problem = SurgeryService.validateExact(entry);
        if (problem != null) {
            this.status = refusalLine(problem);
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.pending = entry;
        this.pendingExpiresAt = System.currentTimeMillis() + CONFIRM_WINDOW_MS;
        this.status = I18n.s("toolkit.surgery.confirm", entry.key(),
                I18n.s("toolkit.surgery.mode." + entry.mode().id()));
        this.statusColor = UiColors.WARN;
        applyVisibility(true);
        System.out.println("[ToolkitSurgery] CONFIRM-PENDING " + entry.key());
    }

    private void confirmStage() {
        if (this.pending == null) {
            return;
        }
        if (System.currentTimeMillis() > this.pendingExpiresAt) {
            cancelStage();
            this.status = I18n.s("toolkit.surgery.confirm.expired");
            this.statusColor = UiColors.LOCK;
            return;
        }
        SurgeryEntry staged = this.pending;
        SurgeryProblem problem = SurgeryService.stage(this.minecraft, staged);
        this.pending = null;
        if (problem != null) {
            this.status = refusalLine(problem);
            this.statusColor = UiColors.LOCK;
        } else {
            // Grey, never green: nothing was applied in this JVM.
            this.status = I18n.s("toolkit.surgery.status.pending", staged.key());
            this.statusColor = UiColors.NO_DATA;
            this.notice = I18n.s("toolkit.surgery.retransform.unavailable");
            refresh();
            this.status = I18n.s("toolkit.surgery.status.pending", staged.key());
            this.statusColor = UiColors.NO_DATA;
        }
        applyVisibility(true);
    }

    private void cancelStage() {
        this.pending = null;
        this.status = I18n.s("toolkit.surgery.status.cancelled");
        this.statusColor = UiColors.NEUTRAL;
        applyVisibility(true);
    }

    private void onEntrySelected(RowListWidget.Row row) {
        if (row.payload() instanceof SurgeryEntry entry) {
            this.selectedEntry = entry;
            this.status = I18n.s("toolkit.surgery.status.entry", entry.key(),
                    I18n.s("toolkit.surgery.mode." + entry.effectiveMode().id()));
            this.statusColor = UiColors.NO_DATA;
            applyVisibility(true);
        }
    }

    private void revertSelected() {
        if (this.selectedEntry == null) {
            this.status = I18n.s("toolkit.surgery.status.entry.none");
            this.statusColor = UiColors.WARN;
            return;
        }
        String key = this.selectedEntry.key();
        SurgeryProblem problem = SurgeryService.remove(this.minecraft, key);
        this.selectedEntry = null;
        if (problem != null) {
            this.status = refusalLine(problem);
            this.statusColor = UiColors.LOCK;
        } else {
            // Deliberately grey: a class already transformed in this JVM stays so.
            this.status = I18n.s("toolkit.surgery.status.reverted", key);
            this.statusColor = UiColors.NO_DATA;
            refresh();
            this.status = I18n.s("toolkit.surgery.status.reverted", key);
            this.statusColor = UiColors.NO_DATA;
        }
        applyVisibility(true);
    }

    private void validateProfile() {
        SurgeryProfile.Loaded loaded = SurgeryService.load(this.minecraft);
        if (loaded.profile().size() == 0) {
            this.status = I18n.s("toolkit.surgery.status.profile.empty");
            this.statusColor = UiColors.NO_DATA;
            return;
        }
        int invalid = 0;
        for (SurgeryEntry entry : loaded.profile().entries()) {
            SurgeryProblem problem = SurgeryService.validateExact(entry);
            if (problem != null) {
                invalid++;
                System.out.println("[ToolkitSurgery] INVALID " + problem.line());
            }
        }
        if (invalid == 0) {
            this.status = I18n.s("toolkit.surgery.status.valid", loaded.profile().size());
            this.statusColor = UiColors.OK;
        } else {
            this.status = I18n.s("toolkit.surgery.status.invalid", invalid,
                    loaded.profile().size());
            this.statusColor = UiColors.LOCK;
        }
    }

    private static String refusalLine(SurgeryProblem problem) {
        return I18n.s("toolkit.surgery.status.refused",
                I18n.s(problem.code().key()), problem.detail());
    }

    private static int warningLines() {
        return 3;
    }

    // ------------------------------------------------------------------ render

    public void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int y = this.contentTop + 2;
        String[] warning = {
                I18n.s("toolkit.surgery.warning.1"),
                I18n.s("toolkit.surgery.warning.2"),
                I18n.s("toolkit.surgery.warning.3")
        };
        for (String line : warning) {
            graphics.text(this.font, trim(line, this.width - 20), 10, y, UiColors.LOCK);
            y += 10;
        }

        if (this.pending != null) {
            if (System.currentTimeMillis() > this.pendingExpiresAt) {
                cancelStage();
            } else {
                long seconds = Math.max(0,
                        (this.pendingExpiresAt - System.currentTimeMillis()) / 1000);
                graphics.text(this.font,
                        trim(I18n.s("toolkit.surgery.pending", seconds), this.width - 20),
                        10, this.modeY, UiColors.WARN);
                String confirm = I18n.s("toolkit.surgery.confirm", this.pending.key(),
                        I18n.s("toolkit.surgery.mode." + this.pending.mode().id()));
                int drawn = wrapped(graphics, confirm, 10, this.modeY + 12,
                        this.width - 20, UiColors.WARN, 3);
                if (drawn == 0) {
                    graphics.text(this.font, trim(confirm, this.width - 20), 10,
                            this.modeY + 12, UiColors.WARN);
                }
            }
        } else {
            graphics.text(this.font, trim(this.notice, this.width - 20), 10, this.modeY - 11,
                    UiColors.MUTED);
        }

        graphics.text(this.font, trim(this.status, this.width - 20), 10, this.statusY,
                this.statusColor);
        if (this.height >= 300) {
            for (int i = 0; i < this.problems.size() && i < 1; i++) {
                String line = I18n.s(this.problems.get(i).code().key());
                graphics.text(this.font, trim(line, this.width - 20), 10, this.statusY + 10,
                        UiColors.LOCK);
            }
        }
    }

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
                    graphics.text(this.font, line.substring(0, breakAt), x, y + drawn * 10,
                            color);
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

    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (this.results != null && this.results.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
            return true;
        }
        return this.entries != null
                && this.entries.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    /** Measured layout facts for the evidence report. */
    public String layoutSummary() {
        int overlaps = 0;
        for (int i = 0; i < this.widgets.size(); i++) {
            AbstractWidget a = this.widgets.get(i);
            if (a instanceof ContentPanel || !a.visible) {
                continue;
            }
            for (int j = i + 1; j < this.widgets.size(); j++) {
                AbstractWidget b = this.widgets.get(j);
                if (b instanceof ContentPanel || !b.visible) {
                    continue;
                }
                if (a.getX() < b.getX() + b.getWidth() && b.getX() < a.getX() + a.getWidth()
                        && a.getY() < b.getY() + b.getHeight()
                        && b.getY() < a.getY() + a.getHeight()) {
                    overlaps++;
                }
            }
        }
        return "surgery{searchY=" + this.searchY + ", listTop=" + this.listTop
                + ", modeY=" + this.modeY + ", profileTop=" + this.profileTop
                + ", buttonsY=" + this.buttonsY + ", statusY=" + this.statusY
                + ", widgetOverlaps=" + overlaps + ", screenWidth=" + this.width + "}";
    }

    // -------------------------------------------------------------- evidence

    /** Evidence hook: select the profile row with this exact key. */
    public void selectEntryForEvidence(String key) {
        refresh();
        for (RowListWidget.Row row : this.entries.rows()) {
            if (row.payload() instanceof SurgeryEntry entry && entry.key().equals(key)) {
                this.selectedEntry = entry;
                this.status = I18n.s("toolkit.surgery.status.entry", entry.key(),
                        I18n.s("toolkit.surgery.mode." + entry.effectiveMode().id()));
                this.statusColor = UiColors.NO_DATA;
                return;
            }
        }
    }

    /** Evidence hook: select a real method row by exact owner/name/descriptor. */
    public void selectMethodForEvidence(String owner, String name, String descriptor) {
        List<MethodRef> methods = SurgeryService.methodsOf(
                Minecraft.class.getClassLoader(), owner);
        for (MethodRef method : methods) {
            if (method.name().equals(name) && method.descriptor().equals(descriptor)) {
                this.selected = method;
                this.notice = I18n.s("toolkit.surgery.selected", method.display());
                this.status = I18n.s("toolkit.surgery.status.selected", method.display());
                this.statusColor = UiColors.NEUTRAL;
                this.stageButton.active = true;
                List<RowListWidget.Row> rows = new ArrayList<>();
                for (MethodRef candidate : methods) {
                    rows.add(new RowListWidget.Row(candidate.display(), candidate, 0, false));
                }
                this.results.setRows(rows);
                return;
            }
        }
    }

    /** Evidence hook: enter the confirmation state for the selected method. */
    public void prepareStageForEvidence() {
        beginStage();
    }

    /** Evidence hook: open the profile path in the status, used by the proof JSON. */
    public Path profilePath() {
        return SurgeryService.profilePath(this.minecraft);
    }
}
