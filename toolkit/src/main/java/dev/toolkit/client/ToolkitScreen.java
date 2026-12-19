package dev.toolkit.client;

import dev.toolkit.core.ClassIndex;
import dev.toolkit.core.GraphNode;
import dev.toolkit.core.GraphWalker;
import dev.toolkit.core.PatchRecord;
import dev.toolkit.core.ReflectAccess;
import dev.toolkit.core.Segment;
import dev.toolkit.core.provenance.FieldReferences;
import dev.toolkit.core.provenance.ImpactModel;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * The three-tab shell: object tree, search, patches. Plain vanilla widgets
 * (Button, EditBox) plus one custom row list.
 */
public final class ToolkitScreen extends Screen {

    private enum Tab {
        TREE, SEARCH, PATCHES, AUTHOR, AUTOMATION, SNAPSHOT, RELOAD, ITEM, TRADES, SURGERY
    }

    private Tab tab = Tab.TREE;

    private final List<RootRef> roots = new ArrayList<>();
    private RootRef root;
    private GraphWalker walker;
    private GraphNode treeRoot;
    private GraphNode selectedNode;
    private final Set<GraphNode> expanded = Collections.newSetFromMap(new IdentityHashMap<>());

    private RowListWidget treeList;
    private RowListWidget searchList;
    private RowListWidget patchList;
    private EditBox valueBox;
    private EditBox searchBox;
    private EditBox hookBox;
    private Button writeButton;
    private PatchRecord selectedPatch;

    // ---- adaptive chrome. contentTop is the first y a tab may use; every tab
    // places its own widgets from it, so a wrapped tab row can never overlap
    // tab content. Values are measured with the real font, never guessed.
    private int contentTop = 26;
    private boolean compactTabs;
    private int tabRows = 1;
    private int authorScrollLines;

    private final List<Button> tabButtons = new ArrayList<>();
    private final List<Button> rootButtons = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> treeWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> searchWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> patchWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> authorWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> automationWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> snapshotWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> reloadWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> itemWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> tradeWidgets = new ArrayList<>();
    private final List<net.minecraft.client.gui.components.AbstractWidget> surgeryWidgets = new ArrayList<>();
    private dev.toolkit.client.automation.AutomationTab automationTab;
    private dev.toolkit.client.SnapshotTab snapshotTab;
    private dev.toolkit.client.reload.ReloadTab reloadTab;
    private dev.toolkit.client.item.ItemTab itemTab;
    private dev.toolkit.client.item.TradesTab tradesTab;
    private dev.toolkit.client.surgery.SurgeryTab surgeryTab;

    // ---- author tab (provenance + impact). Rebuilt only when the selection, the
    // patch view or the static index changes; never per frame.
    private RowListWidget authorList;
    private List<String> authorProvenance = List.of();
    private List<ImpactModel.Line> authorImpact = List.of();
    private List<FieldReferences.Ref> authorRefs = List.of();
    private String authorSignature = "";
    private String authorSummary = I18n.s("toolkit.author.summary.none");
    private PatchRecord lastWrittenPatch;

    private ClassIndex.FieldHit selectedHit;
    private Field searchField;
    private String status = I18n.s("toolkit.status.default");
    private int statusColor = UiColors.NEUTRAL;

    /**
     * Player mode is the simple edit/apply list. Author mode adds provenance and
     * impact: where the selected field is declared, whether the last write reached
     * the saved form, which structures the patch's hooks re-derive, what identity
     * the patch uses, and the globals.json rows (which are labelled "requires the
     * mod" because registry data cannot live in the save).
     */
    private boolean authorMode;
    private Button modeButton;
    private Button predictionButton;
    private String lastPersist = I18n.s("toolkit.author.lastpersist.none");
    private String lastSavedForm = I18n.s("toolkit.author.savedform.none");

    public ToolkitScreen() {
        super(I18n.c("toolkit.window.title"));
    }

    @Override
    protected void init() {
        this.roots.clear();
        this.roots.addAll(RootRef.collect(this.minecraft));
        if (this.root == null) {
            this.root = this.roots.isEmpty() ? null : this.roots.get(0);
        } else {
            RootRef replacement = this.roots.stream()
                    .filter(candidate -> candidate.kind().equals(this.root.kind()))
                    .findFirst()
                    .orElse(null);
            if (replacement != null) {
                this.root = replacement;
            }
        }

        int top = 4;
        this.tabButtons.clear();
        // The tab row is measured, not divided by a constant. At the auto GUI
        // scale (1280x720 picks scale 3 -> 426 logical px) six full labels plus
        // a fixed mode column no longer fit, which ellipsized "Automation" and
        // hid the honesty text behind it. Order of preference:
        //   1. full labels + mode/prediction on one row;
        //   2. compact labels + mode/prediction on one row (hover tooltip);
        //   3. compact tabs on row 0, mode/prediction on row 1.
        TabPlan plan = planTabs(this.width);
        this.compactTabs = plan.compact();
        this.tabRows = plan.rows();
        for (Tab candidate : Tab.values()) {
            int width = plan.widths()[candidate.ordinal()];
            int x = plan.tabXs()[candidate.ordinal()];
            this.tabButtons.add(this.addRenderableWidget(Button
                    .builder(Component.literal(tabLabel(candidate, plan.compact())),
                            b -> switchTab(candidate))
                    .bounds(x, top, width, 18).build()));
        }
        this.modeButton = Button.builder(Component.literal(modeLabel()), b -> toggleAuthorMode())
                .bounds(plan.modeX(), plan.sideY(), plan.modeWidth(), 18).build();
        this.addRenderableWidget(this.modeButton);
        // PREDICT entry (toolkit-predict): the read-only prediction/observation tab.
        this.predictionButton = this.addRenderableWidget(Button
                .builder(I18n.c("toolkit.button.prediction"),
                        b -> this.minecraft.gui.setScreen(new PredictionScreen()))
                .bounds(plan.predX(), plan.sideY(), plan.predWidth(), 18).build());
        // Overlay entry (toolkit-worldgen): render-only world overlays, own screen.
        this.addRenderableWidget(Button
                .builder(I18n.c("toolkit.button.overlay"),
                        b -> this.minecraft.gui.setScreen(new dev.toolkit.client.overlay.WorldgenOverlayScreen()))
                .bounds(Math.max(10, plan.modeX() - 64), plan.sideY(), 60, 18).build());
        this.contentTop = plan.contentTop();

        // ---- tree tab. Root buttons are divided from the measured available
        // width, so five of them fit at scale 3 instead of running off-screen.
        this.rootButtons.clear();
        this.treeWidgets.clear();
        int rootY = this.contentTop + 2;
        int rootAvail = this.width - 20;
        int rootGap = 4;
        int rootWidth = Math.max(54, (rootAvail - rootGap * 4) / 5);
        boolean rootCompact = rootWidth < this.font.width(I18n.s("toolkit.root.blockentity")) + 8;
        for (String kind : List.of("player", "level", "blockstate", "blockentity", "entity")) {
            Button button = Button.builder(I18n.c(shortKindKey(kind, rootCompact)),
                    b -> selectRoot(kind))
                    .bounds(10 + this.rootButtons.size() * (rootWidth + rootGap), rootY,
                            rootWidth, 18)
                    .build();
            this.rootButtons.add(this.addRenderableWidget(button));
            this.treeWidgets.add(button);
        }
        int listTop = rootY + 22;
        this.treeList = this.addRenderableWidget(new RowListWidget(10, listTop, this.width - 20,
                Math.max(24, this.height - 72 - listTop), this.font));
        this.treeList.setOnSelect(row -> onTreeRow(row, false));
        this.treeList.setOnActivate(row -> onTreeRow(row, true));
        this.treeWidgets.add(this.treeList);

        // ---- search tab
        this.searchWidgets.clear();
        int searchTop = this.contentTop + 2;
        int byTypeWidth = 80;
        int byNameWidth = Math.max(70, Math.min(110, this.width / 5));
        int searchBoxWidth = Math.max(80, this.width - 20 - byNameWidth - byTypeWidth - 12);
        this.searchBox = new EditBox(this.font, 10, searchTop, searchBoxWidth, 18,
                I18n.c("toolkit.search.hint"));
        this.searchBox.setMaxLength(80);
        this.searchBox.setValue("destroySpeed");
        this.addRenderableWidget(this.searchBox);
        this.searchWidgets.add(this.searchBox);
        Button byName = Button.builder(I18n.c("toolkit.search.byName"), b -> runSearch(false))
                .bounds(10 + searchBoxWidth + 4, searchTop, byNameWidth, 18).build();
        Button byType = Button.builder(I18n.c("toolkit.search.byType"), b -> runSearch(true))
                .bounds(10 + searchBoxWidth + 8 + byNameWidth, searchTop, byTypeWidth, 18).build();
        this.searchWidgets.add(this.addRenderableWidget(byName));
        this.searchWidgets.add(this.addRenderableWidget(byType));
        int searchListTop = searchTop + 22;
        this.searchList = this.addRenderableWidget(new RowListWidget(10, searchListTop,
                this.width - 20, Math.max(24, this.height - 72 - searchListTop), this.font));
        this.searchList.setOnSelect(this::onSearchRow);
        this.searchWidgets.add(this.searchList);

        // ---- patches tab
        this.patchWidgets.clear();
        int patchListTop = this.contentTop + 2;
        this.patchList = this.addRenderableWidget(new RowListWidget(10, patchListTop,
                this.width - 20, Math.max(24, this.height - 118 - patchListTop), this.font));
        this.patchList.setOnSelect(row -> {
            if (row.payload() instanceof PatchRecord patch) {
                this.selectedPatch = patch;
                this.hookBox.setValue(String.join(",", patch.afterApply));
                this.status = I18n.s("toolkit.status.patch.selected", patch.display());
                this.statusColor = UiColors.NEUTRAL;
            }
        });
        this.patchWidgets.add(this.patchList);
        this.hookBox = new EditBox(this.font, 10, this.height - 110, 200, 18,
                I18n.c("toolkit.patches.hook.hint"));
        this.hookBox.setMaxLength(120);
        this.hookBox.setValue("resetSpecialPrices,updateSpecialPrices");
        this.addRenderableWidget(this.hookBox);
        this.patchWidgets.add(this.hookBox);
        Button addHook = Button.builder(I18n.c("toolkit.patches.hook.add"), b -> addHook())
                .bounds(216, this.height - 110, 90, 18).build();
        this.patchWidgets.add(this.addRenderableWidget(addHook));
        Button export = Button.builder(I18n.c("toolkit.patches.export"), b -> {
            this.status = PatchStore.export(this.minecraft);
            this.statusColor = UiColors.OK;
        }).bounds(10, this.height - 86, 100, 18).build();
        Button apply = Button.builder(I18n.c("toolkit.patches.apply"), b -> {
            this.status = PatchStore.applyFile(this.minecraft);
            this.statusColor = UiColors.WARN;
            refreshPatches();
        }).bounds(116, this.height - 86, 100, 18).build();
        Button clear = Button.builder(I18n.c("toolkit.patches.clear"), b -> {
            PatchStore.RECORDS.clear();
            this.selectedPatch = null;
            refreshPatches();
            this.status = I18n.s("toolkit.status.patches.cleared");
        }).bounds(222, this.height - 86, 80, 18).build();
        Button reloadGlobals = Button.builder(I18n.c("toolkit.patches.globals.reload"), b -> {
            Globals.reload(this.minecraft, "ui");
            this.status = Globals.status();
            this.statusColor = UiColors.HEADING;
        }).bounds(310, this.height - 86, 140, 18).build();
        this.patchWidgets.add(this.addRenderableWidget(export));
        this.patchWidgets.add(this.addRenderableWidget(apply));
        this.patchWidgets.add(this.addRenderableWidget(clear));
        this.patchWidgets.add(this.addRenderableWidget(reloadGlobals));

        // ---- author tab: provenance (readers), impact, saved-form status.
        // Two columns with a measured split: the provenance panel is drawn text
        // (scrollable), the reader list is a widget. Both stop above the button
        // row, which is itself above the window title, so nothing overlaps.
        this.authorWidgets.clear();
        int authorY = this.contentTop + 22;
        int rightX = this.width / 2 + 6;
        int rightWidth = this.width / 2 - 16;
        this.authorList = this.addRenderableWidget(new RowListWidget(rightX, authorY,
                rightWidth, Math.max(30, this.height - 46 - authorY), this.font));
        this.authorList.setOnSelect(row -> {
            if (row.payload() instanceof FieldReferences.Ref ref) {
                this.authorSummary = ref.label();
            }
        });
        this.authorList.setOnActivate(row -> {
            if (row.payload() instanceof FieldReferences.Ref) {
                jumpToReaderClass();
            }
        });
        this.authorWidgets.add(this.authorList);
        int buttonW = Math.max(60, (rightWidth - 4) / 2);
        boolean jumpFull = this.font.width(I18n.s("toolkit.author.jump.full")) + 8 <= buttonW;
        Button jumpReader = Button.builder(
                I18n.c(jumpFull ? "toolkit.author.jump.full" : "toolkit.author.jump.short"),
                b -> jumpToReaderClass())
                .bounds(rightX, this.height - 42, buttonW, 18).build();
        boolean logFull = this.font.width(I18n.s("toolkit.author.log.full")) + 8 <= rightWidth - buttonW - 4;
        Button logPanel = Button.builder(
                I18n.c(logFull ? "toolkit.author.log.full" : "toolkit.author.log.short"),
                b -> logAuthorPanel())
                .bounds(rightX + buttonW + 4, this.height - 42,
                        Math.max(50, rightWidth - buttonW - 4), 18).build();
        this.authorWidgets.add(this.addRenderableWidget(jumpReader));
        this.authorWidgets.add(this.addRenderableWidget(logPanel));

        // ---- automation tab: its own widgets and rendering live in AutomationTab.
        // It receives contentTop so a wrapped tab row moves its whole panel down
        // instead of overlapping it.
        this.automationWidgets.clear();
        this.automationTab = new dev.toolkit.client.automation.AutomationTab(this, this.minecraft);
        this.automationTab.init(this::addRenderableWidget, this.width, this.height, this.contentTop);
        this.automationWidgets.addAll(this.automationTab.widgets());

        // ---- snapshot tab: bounded region snapshot/restore (own file).
        this.snapshotWidgets.clear();
        this.snapshotTab = new dev.toolkit.client.SnapshotTab(this, this.minecraft);
        this.snapshotTab.init(this::addRenderableWidget, this.width, this.height, this.contentTop);
        this.snapshotWidgets.addAll(this.snapshotTab.widgets());

        // ---- reload tab: measured full reload, observed dependency map, targeted
        // reload with its closure and fallback. Own file; this is the registration.
        this.reloadWidgets.clear();
        this.reloadTab = new dev.toolkit.client.reload.ReloadTab(this, this.minecraft);
        this.reloadTab.init(this::addRenderableWidget, this.width, this.height, this.contentTop);
        this.reloadWidgets.addAll(this.reloadTab.widgets());

        // ---- item tab: the discoverable entry point to the item workshop.
        this.itemWidgets.clear();
        this.itemTab = new dev.toolkit.client.item.ItemTab(this, this.minecraft);
        this.itemTab.init(this::addRenderableWidget, this.width, this.height, this.contentTop);
        this.itemWidgets.addAll(this.itemTab.widgets());

        // ---- trades tab: the villager-offer editor (integrated server only).
        this.tradeWidgets.clear();
        this.tradesTab = new dev.toolkit.client.item.TradesTab(this, this.minecraft);
        this.tradesTab.init(this::addRenderableWidget, this.width, this.height, this.contentTop);
        this.tradeWidgets.addAll(this.tradesTab.widgets());

        // ---- surgery tab: load-time method disabling, with its own red warning.
        // It is a separate tab rather than a Patches section because it is a
        // different lifecycle (next launch, not live) and the danger text needs
        // the full width; the measured tab row still fits ten short labels.
        this.surgeryWidgets.clear();
        this.surgeryTab = new dev.toolkit.client.surgery.SurgeryTab(this, this.minecraft);
        this.surgeryTab.init(this::addRenderableWidget, this.width, this.height, this.contentTop);
        this.surgeryWidgets.addAll(this.surgeryTab.widgets());

        // ---- shared bottom edit row
        this.valueBox = new EditBox(this.font, 10, this.height - 30, this.width - 150, 18,
                I18n.c("toolkit.value.hint"));
        this.valueBox.setMaxLength(4096);
        this.addRenderableWidget(this.valueBox);
        this.writeButton = Button.builder(I18n.c("toolkit.button.write"), b -> writeSelected())
                .bounds(this.width - 134, this.height - 30, 124, 18).build();
        this.addRenderableWidget(this.writeButton);

        if (this.root != null) {
            setRoot(this.root, false);
        } else {
            this.status = I18n.s("toolkit.status.no.world");
        }
        applyTab();
        refreshPatches();
    }

    private static String title(Tab tab) {
        return switch (tab) {
            case TREE -> I18n.s("toolkit.tab.tree.title");
            case SEARCH -> I18n.s("toolkit.tab.search.title");
            case PATCHES -> I18n.s("toolkit.tab.patches.title", PatchStore.RECORDS.size());
            case AUTHOR -> I18n.s("toolkit.tab.author");
            case AUTOMATION -> I18n.s("toolkit.tab.automation");
            case SNAPSHOT -> I18n.s("toolkit.tab.snapshot");
            case RELOAD -> I18n.s("toolkit.tab.reload");
            case ITEM -> I18n.s("toolkit.tab.item");
            case TRADES -> I18n.s("toolkit.tab.trades");
            case SURGERY -> I18n.s("toolkit.tab.surgery");
        };
    }

    /**
     * Full label, or the compact label used when the row would not fit. The
     * compact label is never a mystery: the selected tab's full name is in the
     * window title and a hover tooltip shows it.
     */
    private static String tabLabel(Tab tab, boolean compact) {
        return switch (tab) {
            case TREE -> I18n.s("toolkit.tab.tree");
            case SEARCH -> I18n.s(compact ? "toolkit.tab.search.short" : "toolkit.tab.search");
            case PATCHES -> I18n.s(compact ? "toolkit.tab.patches.short" : "toolkit.tab.patches");
            case AUTHOR -> I18n.s("toolkit.tab.author");
            case AUTOMATION -> I18n.s(compact ? "toolkit.tab.automation.short" : "toolkit.tab.automation");
            case SNAPSHOT -> I18n.s(compact ? "toolkit.tab.snapshot.short" : "toolkit.tab.snapshot");
            case RELOAD -> I18n.s("toolkit.tab.reload");
            case ITEM -> I18n.s("toolkit.tab.item");
            case TRADES -> I18n.s("toolkit.tab.trades");
            case SURGERY -> I18n.s(compact ? "toolkit.tab.surgery.short" : "toolkit.tab.surgery");
        };
    }

    private int tabWidth(Tab tab, boolean compact) {
        return this.font.width(tabLabel(tab, compact)) + 10;
    }

    private int rowWidth(boolean compact, int gap) {
        int total = 0;
        for (Tab candidate : Tab.values()) {
            total += tabWidth(candidate, compact) + gap;
        }
        return total - gap;
    }

    private record TabPlan(boolean compact, int rows, int[] widths, int[] tabXs,
            int modeX, int sideY, int modeWidth, int predX, int predWidth, int contentTop) {}

    /**
     * The one place the tab-row decision is made. It is pure measurement over the
     * real font, so the same function drives {@link #init()} and the layout
     * report; the evidence for "fits at width N" is this function's output.
     */
    private TabPlan planTabs(int screenWidth) {
        // Gap 2 (was 3 before the 10th tab): the measured 427-px row had 237 px
        // of compact labels and a 145-px mode/prediction column; the Surgery tab
        // needs those 10 pixels to stay on one row. The decision is still pure
        // measurement over the real font, and the fallback to two rows remains.
        int gap = 2;
        int top = 4;
        int modeWidth = this.font.width(modeLabel()) + 14;
        int predWidth = this.font.width(I18n.s("toolkit.button.prediction")) + 14;
        int sideWidth = modeWidth + 6 + predWidth;
        int avail = screenWidth - 20;
        boolean fullOne = rowWidth(false, gap) + 8 + sideWidth <= avail;
        boolean compactOne = rowWidth(true, gap) + 8 + sideWidth <= avail;
        boolean compact = !fullOne;
        int rows = (fullOne || compactOne) ? 1 : 2;
        int count = Tab.values().length;
        int[] widths = new int[count];
        int[] xs = new int[count];
        if (rows == 1) {
            int x = 10;
            for (Tab tab : Tab.values()) {
                widths[tab.ordinal()] = tabWidth(tab, compact);
                xs[tab.ordinal()] = x;
                x += widths[tab.ordinal()] + gap;
            }
        } else {
            int width = Math.max(32, (avail - gap * (count - 1)) / count);
            for (Tab tab : Tab.values()) {
                widths[tab.ordinal()] = width;
                xs[tab.ordinal()] = 10 + tab.ordinal() * (width + gap);
            }
        }
        int sideY = rows == 1 ? top : top + 18 + 3;
        int contentTop = rows == 1 ? top + 18 + 4 : sideY + 18 + 4;
        return new TabPlan(compact, rows, widths, xs,
                screenWidth - 10 - predWidth - 6 - modeWidth, sideY, modeWidth,
                screenWidth - 10 - predWidth, predWidth, contentTop);
    }

    /**
     * Layout plan for an arbitrary logical screen size. Used by the evidence run
     * for sizes this window cannot produce: a 1280x720 window clamps GUI scale 4
     * back to 3, so 320x180 is measured here instead of pretending a duplicate
     * frame was scale 4.
     */
    public String planReport(int screenWidth, int screenHeight) {
        TabPlan plan = planTabs(screenWidth);
        int tabRight = 0;
        for (int i = 0; i < plan.widths().length; i++) {
            tabRight = Math.max(tabRight, plan.tabXs()[i] + plan.widths()[i]);
        }
        int modeRight = plan.modeX() + plan.modeWidth();
        int predRight = plan.predX() + plan.predWidth();
        boolean fits = tabRight <= screenWidth - 6 && modeRight <= screenWidth - 6
                && predRight <= screenWidth - 6;
        return "plan{size=" + screenWidth + "x" + screenHeight + " rows=" + plan.rows()
                + " labels=" + (plan.compact() ? "compact" : "full")
                + " tabRight=" + tabRight + " modeRight=" + modeRight
                + " predRight=" + predRight + " contentTop=" + plan.contentTop()
                + " fits=" + fits + "}";
    }

    /** Evidence driver hook: open this screen on the Reload tab. */
    public void showReloadTab() {
        this.tab = Tab.RELOAD;
        applyTab();
    }

    private void toggleAuthorMode() {        this.authorMode = !this.authorMode;
        this.modeButton.setMessage(Component.literal(modeLabel()));
        System.out.println("[ToolkitUI] mode=" + (this.authorMode ? "author" : "player"));
        this.authorSignature = "";
        applyTab();
    }

    /** Compact-label tooltip, drawn only when the row fell back to short labels. */
    private void drawCompactTabHint(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        if (!this.compactTabs) {
            return;
        }
        for (int i = 0; i < this.tabButtons.size(); i++) {
            Button button = this.tabButtons.get(i);
            if (mouseX < button.getX() || mouseX >= button.getX() + button.getWidth()
                    || mouseY < button.getY() || mouseY >= button.getY() + button.getHeight()) {
                continue;
            }
            String full = tabLabel(Tab.values()[i], false);
            if (full.equals(tabLabel(Tab.values()[i], true))) {
                continue;
            }
            int textWidth = this.font.width(full);
            int x = Math.max(2, Math.min(mouseX + 6, this.width - textWidth - 8));
            int y = Math.min(this.height - 14, mouseY + 12);
            graphics.fill(x - 2, y - 2, x + textWidth + 2, y + 11, 0xF0101010);
            graphics.text(this.font, full, x, y, UiColors.HEADING);
        }
    }

    private static String shortKindKey(String kind, boolean compact) {
        return switch (kind) {
            case "player" -> "toolkit.root.player";
            case "level" -> "toolkit.root.level";
            case "blockstate" -> compact ? "toolkit.root.block.short" : "toolkit.root.block";
            case "blockentity" -> compact ? "toolkit.root.blockentity.short" : "toolkit.root.blockentity";
            default -> compact ? "toolkit.root.entity.short" : "toolkit.root.entity";
        };
    }

    private String modeLabel() {
        return I18n.s(this.authorMode ? "toolkit.mode.author" : "toolkit.mode.player");
    }

    private void switchTab(Tab next) {
        this.tab = next;
        this.clearFocus();
        applyTab();
    }

    private void applyTab() {
        boolean tree = this.tab == Tab.TREE;
        boolean search = this.tab == Tab.SEARCH;
        boolean patches = this.tab == Tab.PATCHES;
        boolean author = this.tab == Tab.AUTHOR;
        boolean automation = this.tab == Tab.AUTOMATION;
        boolean snapshot = this.tab == Tab.SNAPSHOT;
        boolean reload = this.tab == Tab.RELOAD;
        boolean item = this.tab == Tab.ITEM;
        boolean trades = this.tab == Tab.TRADES;
        boolean surgery = this.tab == Tab.SURGERY;
        this.rootButtons.forEach(button -> button.visible = tree);
        this.treeWidgets.forEach(widget -> setVisible(widget, tree));
        this.searchWidgets.forEach(widget -> setVisible(widget, search));
        this.patchWidgets.forEach(widget -> setVisible(widget, patches));
        this.authorWidgets.forEach(widget -> setVisible(widget, author));
        this.automationWidgets.forEach(widget -> setVisible(widget, automation));
        this.itemWidgets.forEach(widget -> setVisible(widget, item));
        this.tradeWidgets.forEach(widget -> setVisible(widget, trades));
        this.surgeryWidgets.forEach(widget -> setVisible(widget, surgery));
        if (this.surgeryTab != null) {
            this.surgeryTab.applyVisibility(surgery);
        }
        if (this.reloadTab != null) {
            this.reloadTab.applyVisibility(reload);
        } else {
            this.reloadWidgets.forEach(widget -> setVisible(widget, reload));
        }
        if (this.snapshotTab != null) {
            this.snapshotTab.applyVisibility(snapshot);
        } else {
            this.snapshotWidgets.forEach(widget -> setVisible(widget, snapshot));
        }
        this.valueBox.visible = tree || search;
        this.writeButton.visible = tree || search;
        if (tree) {
            rebuildTreeRows();
        } else if (search) {
            IndexService.ensureBuilding();
        } else if (patches) {
            refreshPatches();
        } else if (automation) {
            this.automationTab.refresh();
        } else if (snapshot) {
            this.snapshotTab.refresh();
        } else if (reload) {
            this.reloadTab.refresh();
        } else if (item) {
            this.itemTab.refresh();
        } else if (trades) {
            this.tradesTab.refresh();
        } else if (surgery) {
            this.surgeryTab.refresh();
        } else {
            refreshAuthor();
        }
    }

    private static void setVisible(Object widget, boolean visible) {
        if (widget instanceof net.minecraft.client.gui.components.AbstractWidget abstractWidget) {
            abstractWidget.visible = visible;
        }
    }
    private void selectRoot(String kind) {
        for (RootRef candidate : this.roots) {
            if (candidate.kind().equals(kind)) {
                this.root = candidate;
                setRoot(candidate, true);
                return;
            }
        }
        this.status = I18n.s("toolkit.status.no.live", I18n.s(shortKindKey(kind, false)));
        this.statusColor = UiColors.LOCK;
    }

    private void setRoot(RootRef next, boolean announce) {
        if (next == null || next.value() == null) {
            return;
        }
        this.root = next;
        this.walker = new GraphWalker();
        this.treeRoot = this.walker.root(next.value());
        this.expanded.clear();
        this.expanded.add(this.treeRoot);
        this.selectedNode = null;
        this.selectedHit = null;
        this.searchField = null;
        this.valueBox.setValue("");
        this.status = I18n.s("toolkit.status.root", next.kind(), next.id());
        this.statusColor = UiColors.NEUTRAL;
        if (announce) {
            System.out.println("[Toolkit] tree root " + next.kind() + " id=" + next.id()
                    + " class=" + next.value().getClass().getName());
        }
        rebuildTreeRows();
    }

    private void rebuildTreeRows() {
        if (this.treeRoot == null) {
            this.treeList.setRows(List.of());
            return;
        }
        List<RowListWidget.Row> rows = new ArrayList<>();
        rows.add(new RowListWidget.Row(this.root == null
                ? I18n.s("toolkit.tree.root") : this.root.label(), this.treeRoot, 0, true));
        addTreeRows(this.treeRoot, 1, rows);
        this.treeList.setRows(rows);
    }

    private void addTreeRows(GraphNode node, int depth, List<RowListWidget.Row> rows) {
        if (!this.expanded.contains(node)) {
            return;
        }
        for (GraphNode child : node.children()) {
            String value = child.displayValue();
            rows.add(new RowListWidget.Row(child.displayLabel() + " = " + value, child, depth, false));
            if (this.expanded.contains(child)) {
                addTreeRows(child, depth + 1, rows);
            }
        }
    }

    private void onTreeRow(RowListWidget.Row row, boolean activate) {
        if (!(row.payload() instanceof GraphNode node)) {
            return;
        }
        this.selectedHit = null;
        this.selectedNode = node;
        this.searchField = null;
        if (node.segment() == null) {
            this.status = I18n.s("toolkit.status.tree.root",
                    this.root == null ? "" : this.root.label());
            return;
        }
        this.status = node.path() + " : " + node.declaredType().getName()
                + (node.editable()
                        ? I18n.s("toolkit.status.field.unsafe")
                        : I18n.s("toolkit.status.field.noteditable"));
        this.statusColor = UiColors.NEUTRAL;
        this.valueBox.setValue(editText(node.value()));
        if (activate && node.hasChildren()) {
            toggleExpanded(node);
        } else if (!node.hasChildren() && this.expanded.contains(node)) {
            this.expanded.remove(node);
            rebuildTreeRows();
        }
    }

    private void toggleExpanded(GraphNode node) {
        if (!this.expanded.add(node)) {
            this.expanded.remove(node);
        }
        rebuildTreeRows();
        Integer rowIndex = null;
        List<RowListWidget.Row> rows = this.treeList.rows();
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).payload() == node) {
                rowIndex = i;
                break;
            }
        }
        if (rowIndex != null) {
            // Keep the clicked node selected visually; the list rebuild resets it.
            this.treeList.setRows(rows);
        }
    }

    private void runSearch(boolean byType) {
        String query = this.searchBox.getValue().trim();
        IndexService.ensureBuilding();
        ClassIndex index = IndexService.index();
        if (index == null) {
            this.status = IndexService.status();
            this.statusColor = UiColors.WARN;
            return;
        }
        List<ClassIndex.FieldHit> hits = byType
                ? index.byType(query.isEmpty() ? "float" : query, 300)
                : index.byNameContains(query, 300);
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (ClassIndex.FieldHit hit : hits) {
            rows.add(new RowListWidget.Row(hit.display(), hit, 0, false));
        }
        this.searchList.setRows(rows);
        this.status = I18n.s("toolkit.status.search", hits.size(),
                I18n.s(byType ? "toolkit.search.mode.type" : "toolkit.search.mode.name"),
                query, IndexService.status());
        this.statusColor = UiColors.NEUTRAL;
        System.out.println("[ToolkitIndex] search " + (byType ? "type" : "name") + "=" + query
                + " hits=" + hits.size());
    }

    private void onSearchRow(RowListWidget.Row row) {
        if (!(row.payload() instanceof ClassIndex.FieldHit hit)) {
            return;
        }
        this.selectedHit = hit;
        this.selectedNode = null;
        this.searchField = null;
        this.status = hit.display();
        this.statusColor = UiColors.NEUTRAL;
        if (this.root == null || this.root.value() == null) {
            return;
        }
        try {
            Class<?> declaring = Class.forName(hit.className());
            if (declaring.isInstance(this.root.value())) {
                Field field = ReflectAccess.findField(this.root.value().getClass(), hit.fieldName());
                if (field != null) {
                    this.searchField = field;
                    this.valueBox.setValue(editText(ReflectAccess.read(this.root.value(), field)));
                    this.status = I18n.s("toolkit.status.search.live", hit.display(),
                            editText(ReflectAccess.read(this.root.value(), field)));
                }
            } else {
                this.status = I18n.s("toolkit.status.search.noinstance", hit.display());
                this.valueBox.setValue("");
            }
        } catch (Throwable failure) {
            this.status = I18n.s("toolkit.status.search.unresolved", hit.className(),
                    failure.getMessage());
            this.statusColor = UiColors.LOCK;
        }
    }

    private void writeSelected() {
        if (this.selectedNode != null && this.selectedNode.segment() != null) {
            GraphNode node = this.selectedNode;
            if (isEntityIdentityNode(node)) {
                writeEntityUuid(node, node.field());
                return;
            }
            Object before = node.value();
            SavedForm.Snapshot savedBefore = SavedForm.capture(this.root.value());
            GraphNode.WriteOutcome outcome = node.write(this.valueBox.getValue());
            if (!outcome.ok()) {
                this.status = I18n.s("toolkit.status.write.failed", outcome.message());
                this.statusColor = UiColors.LOCK;
                return;
            }
            this.status = I18n.s("toolkit.status.write.ok", outcome.mechanism());
            Object after = readAfter(node);
            PatchRecord patch = recordPatch(node.segments(), node.path(), node.editType(), after,
                    outcome.mechanism(), before);
            notePersistence(patch, savedBefore);
            refreshTree();
            return;
        }
        if (this.selectedHit != null && this.searchField != null && this.root != null) {
            Field field = this.searchField;
            if (this.root.kind().equals("entity") && this.root.serverSide()
                    && field.getType() == java.util.UUID.class) {
                writeEntityUuid(null, field);
                return;
            }
            Object before = ReflectAccess.read(this.root.value(), field);
            SavedForm.Snapshot savedBefore = SavedForm.capture(this.root.value());
            try {
                Object parsed = dev.toolkit.core.Values.parse(this.valueBox.getValue(),
                        dev.toolkit.core.Values.unbox(field.getType()));
                ReflectAccess.WriteResult result = ReflectAccess.write(this.root.value(), field, parsed);
                this.status = I18n.s("toolkit.status.wrote", field.getName(), result.mechanism(),
                        editText(result.before()), editText(result.after()));
                this.statusColor = UiColors.OK;
                PatchRecord patch = recordPatch(List.of(Segment.field(field.getName())), field.getName(),
                        field.getType(), result.after(), result.mechanism(), before);
                notePersistence(patch, savedBefore);
            } catch (RuntimeException failure) {
                this.status = I18n.s("toolkit.status.write.failed", failure.getMessage());
                this.statusColor = UiColors.LOCK;
            }
            return;
        }
        this.status = I18n.s("toolkit.status.select.editable");
        this.statusColor = UiColors.WARN;
    }

    /** True for a UUID field on the entity root itself, which needs identity repair. */
    private boolean isEntityIdentityNode(GraphNode node) {
        return this.root != null && this.root.kind().equals("entity") && this.root.serverSide()
                && node.parent() == this.treeRoot
                && node.field() != null
                && node.field().getType() == java.util.UUID.class;
    }

    private void writeEntityUuid(GraphNode node, Field field) {
        if (this.root == null || !(this.root.value() instanceof net.minecraft.world.entity.Entity)) {
            this.status = I18n.s("toolkit.status.identity.needs.entity");
            this.statusColor = UiColors.LOCK;
            return;
        }
        if (field == null) {
            this.status = I18n.s("toolkit.status.identity.no.uuid");
            this.statusColor = UiColors.LOCK;
            return;
        }
        java.util.UUID newId;
        try {
            newId = java.util.UUID.fromString(this.valueBox.getValue().trim());
        } catch (RuntimeException bad) {
            this.status = I18n.s("toolkit.status.identity.bad.uuid", bad.getMessage());
            this.statusColor = UiColors.LOCK;
            return;
        }
        Object before = node == null ? null : node.value();
        if (before == null) {
            try {
                before = ReflectAccess.read(this.root.value(), field);
            } catch (RuntimeException failure) {
                before = null;
            }
        }
        SavedForm.Snapshot savedBefore = SavedForm.capture(this.root.value());
        EntityIdentity.Outcome outcome = EntityIdentity.rewriteUuid(
                this.root.value(), field, newId, this.minecraft);
        if (!outcome.ok()) {
            this.status = I18n.s("toolkit.status.identity.failed", outcome.message());
            this.statusColor = UiColors.LOCK;
            System.out.println("[Toolkit] identity write failed path=" + field.getName()
                    + " reason=" + outcome.message());
            return;
        }
        this.status = I18n.s("toolkit.status.identity.ok", outcome.message());
        this.statusColor = UiColors.OK;
        System.out.println("[Toolkit] identity write path=" + field.getName()
                + " " + outcome.message() + " plan=" + outcome.planSummary());
        PatchRecord patch = recordPatch(List.of(Segment.field(field.getName())), field.getName(),
                java.util.UUID.class, newId, outcome.mechanism(), before);
        notePersistence(patch, savedBefore);
        refreshTree();
    }

    private void refreshTree() {
        String status = this.status;
        int color = this.statusColor;
        if (this.root != null) {
            setRoot(this.root, false);
        }
        this.status = status;
        this.statusColor = color;
    }

    private void addHook() {
        if (this.selectedPatch == null) {
            this.status = I18n.s("toolkit.status.patch.select.first");
            this.statusColor = UiColors.WARN;
            return;
        }
        String text = this.hookBox.getValue();
        int added = 0;
        for (String piece : text.split("[,;\\s]+")) {
            if (!piece.isBlank()) {
                this.selectedPatch.addAfterApply(piece);
                added++;
            }
        }
        this.status = I18n.s("toolkit.status.patch.hooks.added", added);
        this.statusColor = UiColors.OK;
        System.out.println("[ToolkitPatch] hooks " + this.selectedPatch.rootKind + ":"
                + this.selectedPatch.rootId + " -> " + this.selectedPatch.afterApply);
        refreshPatches();
    }

    private Object readAfter(GraphNode node) {
        try {
            return dev.toolkit.core.Patcher.navigate(this.root.value(), node.segments(), node.segments().size());
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private PatchRecord recordPatch(List<Segment> path, String displayPath, Class<?> type, Object value,
            String mechanism, Object before) {
        if (this.root == null || !this.root.reApplicable()) {
            this.status = this.status + I18n.s("toolkit.status.patch.notexported.kind",
                    this.root == null ? "?" : this.root.kind());
            return null;
        }
        if (this.root.kind().equals("entity") && !this.root.serverSide()) {
            this.status = this.status + I18n.s("toolkit.status.patch.notexported.mirror");
            System.out.println("[ToolkitPatch] not recorded kind=entity id=" + this.root.id()
                    + " reason=client-mirror-only");
            return null;
        }
        String rootId = this.root.patchRootId(this.minecraft);
        PatchRecord patch = PatchRecord.of(this.root.kind(), rootId, path, displayPath, type, value, mechanism);
        patch.setBeforeValue(before);
        PatchStore.add(patch);
        System.out.println("[ToolkitPatch] recorded " + patch.display());
        refreshPatches();
        return patch;
    }

    /**
     * Runs the write-through step for a GUI edit and shows the player/author
     * outcome. {@code runtime only} is shown as such, never as persistent.
     */
    private void notePersistence(PatchRecord patch, SavedForm.Snapshot savedBefore) {
        if (patch == null || this.root == null) {
            return;
        }
        this.lastSavedForm = I18n.s("toolkit.author.savedform", savedBefore.kind(),
                savedBefore.size());
        this.lastWrittenPatch = patch;
        String line = PatchStore.persistAfterEdit(this.root.value(), patch, savedBefore);
        this.lastPersist = line;
        this.status = this.status + "  |  " + line;
        refreshPatches();
    }

    private void refreshPatches() {
        if (this.patchList == null) {
            return;
        }
        if (this.selectedPatch != null && !PatchStore.RECORDS.contains(this.selectedPatch)) {
            this.selectedPatch = null;
        }
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (PatchRecord record : PatchStore.RECORDS) {
            rows.add(new RowListWidget.Row(record.display(), record, 0, false));
        }
        this.patchList.setRows(rows);
    }

    private static String editText(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Enum<?> enumValue) {
            return enumValue.name();
        }
        return String.valueOf(value);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xE8101010);
        // The Automation panel scrolls its whole content under a clip so a row
        // that does not fit is never painted over the tab row or the disclosures.
        boolean clipAutomation = this.tab == Tab.AUTOMATION && this.automationTab != null;
        if (clipAutomation) {
            graphics.enableScissor(0, this.contentTop, this.width,
                    this.automationTab.viewportBottom());
            super.extractRenderState(graphics, mouseX, mouseY, partialTick);
            graphics.disableScissor();
        } else {
            super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.SEARCH) {
            int statusX = 20 + this.searchBox.getWidth() + 8 + 110 + 8 + 80 + 6;
            if (this.font.width(IndexService.status()) + statusX < this.width - 6) {
                graphics.text(this.font, IndexService.status(), statusX, this.contentTop + 7,
                        UiColors.MUTED);
            }
        }
        // Bottom chrome is per tab so a tab's own status/disclosure lines and the
        // window title cannot occupy the same pixel rows. Automation owns all
        // three bottom lines (its status sits where the title would be), the
        // Snapshot tab owns its status lines but leaves the title row alone.
        if (this.tab != Tab.AUTOMATION) {
            graphics.text(this.font, I18n.s("toolkit.window.title.tab", title(this.tab)), 10,
                    this.height - 8, UiColors.MUTED);
        }
        if (this.tab != Tab.AUTOMATION && this.tab != Tab.SNAPSHOT
                && this.tab != Tab.SURGERY) {
            int statusY = this.tab == Tab.AUTHOR ? this.height - 20 : this.height - 44;
            graphics.text(this.font, trim(this.status, this.width - 30), 10, statusY,
                    this.statusColor);
        }
        if (this.tab == Tab.TREE && this.root != null) {
            graphics.text(this.font, trim(I18n.s("toolkit.tree.root.line",
                    this.root.kind(), this.root.id(),
                    I18n.s(this.root.serverSide()
                            ? "toolkit.side.save" : "toolkit.side.client")),
                    this.width - 30), 10, this.height - 68, UiColors.HEADING);
        }
        // globals.json is registry data: always labelled as mod-dependent, in both
        // modes, because it is the one kind of edit that cannot be in the save.
        if (this.tab == Tab.PATCHES || (this.authorMode && this.tab != Tab.AUTHOR)) {
            graphics.text(this.font, trim(I18n.s("toolkit.globals.line", Globals.status()),
                    this.width - 30), 10, this.height - 56, UiColors.WARN);
        }
        if (this.authorMode && this.tab != Tab.AUTHOR) {
            drawAuthorPanel(graphics);
        }
        if (this.tab == Tab.AUTOMATION && this.automationTab != null) {
            this.automationTab.render(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.SNAPSHOT && this.snapshotTab != null) {
            this.snapshotTab.render(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.RELOAD && this.reloadTab != null) {
            this.reloadTab.render(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.ITEM && this.itemTab != null) {
            this.itemTab.render(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.TRADES && this.tradesTab != null) {
            this.tradesTab.render(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.SURGERY && this.surgeryTab != null) {
            this.surgeryTab.render(graphics, mouseX, mouseY, partialTick);
        }
        if (this.tab == Tab.AUTHOR) {
            refreshAuthor();
            drawAuthorTab(graphics);
        }
        drawCompactTabHint(graphics, mouseX, mouseY);
    }

    /**
     * Author-mode side panel on non-Author tabs. It paints an opaque column so
     * the list underneath cannot show through (that was the old text-on-text
     * overlap); lines that do not fit are counted instead of being drawn past
     * the panel.
     */
    private void drawAuthorPanel(net.minecraft.client.gui.GuiGraphicsExtractor graphics) {
        List<String> lines = authorLines();
        int x = this.width / 2 + 4;
        int width = this.width / 2 - 16;
        int y = this.contentTop + 4;
        int bottom = this.height - 60;
        int maxLines = Math.max(1, (bottom - y) / 11);
        graphics.fill(x - 3, y - 3, this.width - 4, bottom, 0xFF202430);
        int shown = Math.min(lines.size(), maxLines);
        boolean more = shown < lines.size();
        int realLines = more ? Math.max(0, shown - 1) : shown;
        for (int i = 0; i < realLines; i++) {
            graphics.text(this.font, trim(lines.get(i), width), x, y + i * 11,
                    i == 0 ? UiColors.HEADING : UiColors.NEUTRAL);
        }
        if (more) {
            graphics.text(this.font,
                    I18n.s("toolkit.author.panel.more", lines.size() - realLines),
                    x, y + realLines * 11, UiColors.WARN);
        }
    }

    private List<String> authorLines() {
        List<String> lines = new ArrayList<>();
        lines.add(I18n.s("toolkit.author.title"));
        if (this.selectedNode != null) {
            GraphNode node = this.selectedNode;
            String declared = node.field() == null ? I18n.s("toolkit.author.container")
                    : node.field().getDeclaringClass().getName() + "#" + node.field().getName()
                            + " " + java.lang.reflect.Modifier.toString(node.field().getModifiers())
                            + " : " + node.editType().getName();
            lines.add(I18n.s("toolkit.author.selected", node.path(), declared));
        } else {
            lines.add(I18n.s("toolkit.author.selected.none"));
        }
        lines.add(I18n.s("toolkit.author.lastwrite", this.lastSavedForm));
        lines.add(I18n.s("toolkit.author.writethrough", this.lastPersist));
        if (this.selectedPatch != null) {
            lines.add(I18n.s("toolkit.author.patch.impact", this.selectedPatch.provenance()));
            lines.add(I18n.s("toolkit.author.patch.hooks"));
        } else {
            lines.add(I18n.s("toolkit.author.patch.none"));
        }
        if (this.root != null) {
            lines.add(I18n.s("toolkit.author.target", this.root.kind(), this.root.id(),
                    this.root.serverSide(), this.root.label()));
        }
        lines.add(I18n.s("toolkit.author.globals", Globals.status()));
        for (Globals.Applied applied : Globals.applied()) {
            lines.add("  " + applied.line());
        }
        return lines;
    }

    // ------------------------------------------------------------ author tab

    /** The selected field in a form that needs no live object. */
    private record SelectedField(String className, String fieldName, String typeName,
            String modifiers, boolean isStatic, boolean isFinal, Field field,
            ClassIndex.FieldHit hit) {}

    private SelectedField selectedFieldInfo() {
        if (this.selectedNode != null && this.selectedNode.field() != null) {
            Field field = this.selectedNode.field();
            int mods = field.getModifiers();
            return new SelectedField(field.getDeclaringClass().getName(), field.getName(),
                    dev.toolkit.core.Values.typeName(field.getType()),
                    java.lang.reflect.Modifier.toString(mods),
                    java.lang.reflect.Modifier.isStatic(mods),
                    java.lang.reflect.Modifier.isFinal(mods), field, null);
        }
        if (this.selectedHit != null) {
            ClassIndex.FieldHit hit = this.selectedHit;
            return new SelectedField(hit.className(), hit.fieldName(), hit.typeName(),
                    hit.modifiers(), hit.isStatic(), hit.isFinal(), null, hit);
        }
        return null;
    }

    /** The recorded patch that most specifically belongs to the current selection. */
    private PatchRecord authorPatch() {
        SelectedField selected = selectedFieldInfo();
        if (selected != null) {
            for (int i = PatchStore.RECORDS.size() - 1; i >= 0; i--) {
                PatchRecord candidate = PatchStore.RECORDS.get(i);
                String path = candidate.displayPath == null ? "" : candidate.displayPath;
                if (path.equals(selected.fieldName())
                        || path.endsWith("." + selected.fieldName())
                        || path.contains("['" + selected.fieldName() + "']")) {
                    return candidate;
                }
            }
        }
        if (this.selectedPatch != null) {
            return this.selectedPatch;
        }
        return this.lastWrittenPatch;
    }

    /** Rebuilds the cached provenance/impact view only when its inputs changed. */
    private void refreshAuthor() {
        if (this.authorList == null) {
            return;
        }
        SelectedField field = selectedFieldInfo();
        PatchRecord patch = authorPatch();
        FieldReferences.FieldReading reading = field == null ? null
                : ProvenanceService.reading(field.className(), field.fieldName(), field.typeName());
        String signature = (field == null ? "-"
                : field.className() + "#" + field.fieldName() + ":" + field.typeName())
                + "|" + (this.root == null ? "-" : this.root.kind() + "/" + this.root.id()
                        + "/" + this.root.serverSide())
                + "|" + ProvenanceService.serial()
                + "|" + (patch == null ? "-" : patch.provenance())
                + "|" + this.lastPersist
                + "|" + this.lastSavedForm
                + "|" + PatchStore.RECORDS.size();
        if (signature.equals(this.authorSignature)) {
            return;
        }
        this.authorSignature = signature;

        List<String> provenance = new ArrayList<>();
        provenance.add(I18n.s("toolkit.author.title"));
        if (field == null) {
            provenance.add(I18n.s("toolkit.author.no.field"));
            this.authorProvenance = List.copyOf(provenance);
            this.authorImpact = List.of(new ImpactModel.Line(ImpactModel.Kind.UNKNOWN,
                    "", "toolkit.impact.unknown.nofield"));
            this.authorRefs = List.of();
            this.authorSummary = I18n.s("toolkit.author.summary.none");
            this.authorList.setRows(List.of());
            return;
        }
        provenance.add(I18n.s("toolkit.author.declared", field.className(), field.fieldName()));
        provenance.add(I18n.s("toolkit.author.type", field.typeName(),
                field.modifiers().isBlank() ? I18n.s("toolkit.author.modifiers.package")
                        : field.modifiers()));
        provenance.add(I18n.s("toolkit.author.staticfinal", field.isStatic(), field.isFinal()));
        if (this.selectedNode != null) {
            provenance.add(I18n.s("toolkit.author.treepath", this.selectedNode.path()));
        }
        provenance.add(I18n.s("toolkit.author.target.prov", this.root == null
                ? I18n.s("toolkit.author.none")
                : this.root.kind() + ":" + this.root.id()
                        + I18n.s(this.root.serverSide()
                                ? "toolkit.side.save.paren" : "toolkit.side.client.paren")));
        provenance.add(I18n.s("toolkit.author.refindex", ProvenanceService.status()));
        if (reading != null) {
            provenance.add(I18n.s("toolkit.author.readers", reading.distinctReaderMethods(),
                    reading.readerClasses(), reading.readerSites(),
                    reading.complete() ? "" : I18n.s("toolkit.author.incomplete")));
            provenance.add(I18n.s("toolkit.author.writers", reading.writerSites()));
        } else {
            provenance.add(I18n.s("toolkit.author.readers.waiting"));
        }
        provenance.add(I18n.s("toolkit.author.savedform", savedFormStatus()));
        provenance.add(I18n.s("toolkit.author.lastwrite.short", this.lastPersist));
        this.authorProvenance = List.copyOf(provenance);

        ImpactModel.ReaderFacts readerFacts = reading == null
                ? ImpactModel.ReaderFacts.notBuilt()
                : new ImpactModel.ReaderFacts(true, reading.complete(), reading.readerSites(),
                        reading.distinctReaderMethods(), reading.readerClasses(), reading.note());
        ImpactModel.FieldFacts fieldFacts = new ImpactModel.FieldFacts(field.className(),
                field.fieldName(), field.typeName(), field.modifiers(), field.isStatic(),
                field.isFinal(), true);
        ImpactModel.PersistenceFacts persistenceFacts = new ImpactModel.PersistenceFacts(
                this.root == null ? "" : this.root.kind(),
                this.root != null && this.root.serverSide(),
                savedFormProbeSupported(),
                this.root == null ? ""
                        : I18n.s("toolkit.savedform.serialiser", this.root.kind()),
                patch != null && patch.afterApply != null ? patch.afterApply : List.of(),
                patch != null && patch.savedFormKind != null && !patch.savedFormKind.isBlank()
                        ? patch.persistent : null,
                patch == null ? "" : patch.persistRoute,
                patch == null ? List.of() : patch.savedFormPaths);
        ImpactModel.Report report = ImpactModel.derive(fieldFacts, readerFacts, persistenceFacts,
                patchFacts(patch));
        this.authorImpact = report.lines();
        this.authorSummary = I18n.s("toolkit.author.summary", report.known(), report.unknown())
                + "  |  " + (reading == null
                        ? I18n.s("toolkit.author.readers.pending")
                        : I18n.s("toolkit.author.reader.sites", reading.readerSites()));

        List<RowListWidget.Row> rows = new ArrayList<>();
        if (reading == null) {
            rows.add(new RowListWidget.Row(I18n.s("toolkit.author.refs.building"), null, 0, true));
        } else {
            rows.add(new RowListWidget.Row(I18n.s("toolkit.author.refs.readers",
                    reading.distinctReaderMethods(), reading.readerSites()), null, 0, true));
            if (reading.readers().isEmpty()) {
                rows.add(new RowListWidget.Row(I18n.s("toolkit.author.refs.noreaders"), null, 0, false));
            }
            for (FieldReferences.Ref ref : reading.readers()) {
                rows.add(new RowListWidget.Row(ref.owner() + "#" + ref.method(), ref, 0, false));
            }
            if (!reading.complete() && !reading.note().isBlank()) {
                rows.add(new RowListWidget.Row(I18n.s("toolkit.author.refs.incomplete",
                        reading.note()), null, 0, true));
            }
            rows.add(new RowListWidget.Row(I18n.s("toolkit.author.refs.writers",
                    reading.writerSites()), null, 0, true));
            for (FieldReferences.Ref ref : reading.writers()) {
                rows.add(new RowListWidget.Row(ref.owner() + "#" + ref.method(), ref, 0, false));
            }
            this.authorRefs = new ArrayList<>(reading.readers());
        }
        this.authorList.setRows(rows);
    }

    private ImpactModel.PatchFacts patchFacts(PatchRecord patch) {
        if (patch == null) {
            return ImpactModel.PatchFacts.none();
        }
        if ("blockstate".equals(patch.rootKind)) {
            String route = patch.persistRoute.isBlank() ? ""
                    : I18n.s("toolkit.impact.patch.route", patch.persistRoute);
            return new ImpactModel.PatchFacts(
                    I18n.s("toolkit.impact.patch.requiresmod", route), true, false);
        }
        if (patch.savedFormKind != null && !patch.savedFormKind.isBlank() && !patch.persistent) {
            return new ImpactModel.PatchFacts(
                    I18n.s("toolkit.impact.patch.runtime", patch.savedFormKind), false, true);
        }
        if (patch.persistent) {
            String via = patch.persistRoute.isBlank() ? ""
                    : I18n.s("toolkit.impact.patch.via", patch.persistRoute);
            return new ImpactModel.PatchFacts(
                    I18n.s("toolkit.impact.patch.saved", via), false, false);
        }
        return new ImpactModel.PatchFacts(I18n.s("toolkit.impact.patch.recorded"), false, false);
    }

    private boolean savedFormProbeSupported() {
        if (this.root == null || this.root.value() == null) {
            return false;
        }
        Object value = this.root.value();
        return value instanceof net.minecraft.world.entity.Entity
                || value instanceof net.minecraft.world.level.block.entity.BlockEntity
                || value instanceof net.minecraft.server.level.ServerLevel
                || value instanceof net.minecraft.world.level.storage.PrimaryLevelData
                || value instanceof net.minecraft.world.level.saveddata.SavedData;
    }

    private String savedFormStatus() {
        if (this.root == null) {
            return I18n.s("toolkit.savedform.no.target");
        }
        if ("blockstate".equals(this.root.kind())) {
            return I18n.s("toolkit.savedform.requires.mod");
        }
        if (savedFormProbeSupported()) {
            return I18n.s("toolkit.savedform.probe", this.root.kind());
        }
        return I18n.s("toolkit.savedform.unknown",
                this.root.value().getClass().getSimpleName());
    }

    /**
     * Author tab: a scrollable provenance/impact column on the left and the
     * reader list widget on the right. The column is clipped to its panel and
     * reports how many lines are off-screen, so it never draws over the reader
     * list, the button row or the title.
     */
    private void drawAuthorTab(net.minecraft.client.gui.GuiGraphicsExtractor graphics) {
        int leftX = 10;
        int leftWidth = this.width / 2 - 22;
        int top = this.contentTop;
        int bottom = this.height - 46;
        graphics.fill(4, top, this.width / 2, bottom, 0xFF202430);
        List<String> texts = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();
        for (int i = 0; i < this.authorProvenance.size(); i++) {
            texts.add(this.authorProvenance.get(i));
            colors.add(i == 0 ? UiColors.HEADING : UiColors.NEUTRAL);
        }
        texts.add(I18n.s("toolkit.author.impact.title"));
        colors.add(UiColors.MOD);
        for (ImpactModel.Line line : this.authorImpact) {
            int color = switch (line.kind()) {
                case KNOWN -> UiColors.OK;
                case UNKNOWN -> UiColors.WARN;
                case INFO -> UiColors.MUTED;
            };
            texts.add(line.key().isBlank() ? line.text()
                    : I18n.s(line.key(), line.args()));
            colors.add(color);
        }
        int lineHeight = 10;
        int visible = Math.max(1, (bottom - top - 12) / lineHeight);
        int maxScroll = Math.max(0, texts.size() - visible);
        this.authorScrollLines = Math.max(0, Math.min(this.authorScrollLines, maxScroll));
        for (int i = 0; i < visible; i++) {
            int index = this.authorScrollLines + i;
            if (index >= texts.size()) {
                break;
            }
            graphics.text(this.font, trim(texts.get(index), leftWidth), leftX,
                    top + 2 + i * lineHeight, colors.get(index));
        }
        if (maxScroll > 0) {
            graphics.text(this.font, I18n.s("toolkit.author.scroll",
                            this.authorScrollLines + 1,
                            Math.min(texts.size(), this.authorScrollLines + visible),
                            texts.size()),
                    leftX, bottom - 11, UiColors.MUTED);
        }
        graphics.text(this.font, trim(this.authorSummary, this.width / 2 - 16),
                this.width / 2 + 6, this.contentTop + 2, UiColors.HEADING);
        graphics.text(this.font, trim(I18n.s("toolkit.author.index", ProvenanceService.status()),
                this.width / 2 - 16), this.width / 2 + 6, this.contentTop + 12, UiColors.MUTED);
    }

    private void jumpToReaderClass() {
        if (this.authorList == null) {
            return;
        }
        RowListWidget.Row row = this.authorList.selectedRow();
        if (row == null || !(row.payload() instanceof FieldReferences.Ref ref)) {
            this.status = I18n.s("toolkit.author.reader.select");
            this.statusColor = UiColors.WARN;
            return;
        }
        ClassIndex index = IndexService.index();
        if (index == null) {
            this.status = IndexService.status();
            this.statusColor = UiColors.WARN;
            return;
        }
        List<ClassIndex.FieldHit> hits = index.byClassNameExact(ref.className(), 300);
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (ClassIndex.FieldHit hit : hits) {
            rows.add(new RowListWidget.Row(hit.display(), hit, 0, false));
        }
        this.searchList.setRows(rows);
        this.searchBox.setValue(ref.simpleOwner());
        this.status = I18n.s("toolkit.author.jumped", ref.className(), hits.size());
        this.statusColor = UiColors.OK;
        System.out.println("[ToolkitAuthor] jump reader=" + ref.label()
                + " fields=" + hits.size());
        switchTab(Tab.SEARCH);
    }

    private void logAuthorPanel() {
        SelectedField field = selectedFieldInfo();
        System.out.println("[ToolkitAuthor] panel field="
                + (field == null ? "none" : field.className() + "#" + field.fieldName()
                        + " type=" + field.typeName()));
        System.out.println("[ToolkitAuthor] panel " + ProvenanceService.status());
        for (String line : this.authorProvenance) {
            System.out.println("[ToolkitAuthor] prov " + line);
        }
        for (ImpactModel.Line line : this.authorImpact) {
            System.out.println("[ToolkitAuthor] impact " + line.kind() + " " + line.text());
        }
        int shown = 0;
        for (FieldReferences.Ref ref : this.authorRefs) {
            System.out.println("[ToolkitAuthor] reader " + ref.label());
            if (++shown >= 20) {
                break;
            }
        }
        this.status = I18n.s("toolkit.author.logged", this.authorRefs.size());
        this.statusColor = UiColors.OK;
    }

    /** Author-tab text for the in-game proof; no toolkit internals are hidden. */
    public List<String> authorPanelLinesForEvidence() {
        refreshAuthor();
        List<String> out = new ArrayList<>(this.authorProvenance);
        out.add(I18n.s("toolkit.author.evidence.impact", this.authorSummary));
        for (ImpactModel.Line line : this.authorImpact) {
            out.add(line.kind() + " " + (line.key().isBlank() ? line.text()
                    : I18n.s(line.key(), line.args())));
        }
        return out;
    }

    /**
     * Opens the Author tab on a named field from the field index. Used by the
     * in-game proof so the screenshot shows a real field's readers and impact.
     */
    public void showAuthorFieldForEvidence(String simpleClassName, String fieldName) {
        showAuthorFieldForEvidence(null, simpleClassName, fieldName);
    }

    /**
     * Variant that also installs a deterministic root (the proof uses the
     * sandstone block state so the saved-form label on screen is the registry-data
     * one, not whatever the player happens to be looking at).
     */
    public void showAuthorFieldForEvidence(RootRef evidenceRoot, String simpleClassName,
            String fieldName) {
        if (evidenceRoot != null) {
            this.roots.add(evidenceRoot);
            setRoot(evidenceRoot, false);
        }
        this.authorMode = true;
        if (this.modeButton != null) {
            this.modeButton.setMessage(Component.literal(modeLabel()));
        }
        this.tab = Tab.AUTHOR;
        ClassIndex index = IndexService.index();
        ClassIndex.FieldHit chosen = null;
        if (index != null) {
            List<ClassIndex.FieldHit> pool = simpleClassName.contains(".")
                    ? index.byClassNameExact(simpleClassName, 4000)
                    : index.byClassNameContains(simpleClassName, 4000);
            for (ClassIndex.FieldHit hit : pool) {
                if (hit.fieldName().equals(fieldName)) {
                    chosen = hit;
                    break;
                }
            }
        }
        if (chosen != null) {
            this.selectedHit = chosen;
            this.selectedNode = null;
            this.searchField = null;
            this.status = I18n.s("toolkit.author.field", chosen.display());
            this.statusColor = UiColors.NEUTRAL;
        } else {
            this.status = I18n.s("toolkit.author.field.missing", simpleClassName, fieldName);
            this.statusColor = UiColors.LOCK;
        }
        this.authorSignature = "";
        applyTab();
        refreshAuthor();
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

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (this.tab == Tab.AUTOMATION && this.automationTab != null
                && this.automationTab.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
            return true;
        }
        if (this.tab == Tab.SURGERY && this.surgeryTab != null
                && this.surgeryTab.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
            return true;
        }
        if (this.tab == Tab.AUTHOR && mouseX >= 4 && mouseX < this.width / 2
                && mouseY >= this.contentTop && mouseY < this.height - 46) {
            this.authorScrollLines = Math.max(0,
                    this.authorScrollLines - (int) Math.signum(scrollY) * 3);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    /**
     * Measured layout facts for the evidence run: no pixel is claimed that the
     * widgets do not actually report. Written into the screenshot report so the
     * "fits at scale N" statement is checkable, not asserted.
     */
    public String layoutReport() {
        int tabRight = 0;
        for (Button button : this.tabButtons) {
            tabRight = Math.max(tabRight, button.getX() + button.getWidth());
        }
        StringBuilder out = new StringBuilder();
        out.append("size=").append(this.width).append('x').append(this.height)
                .append(" tabRows=").append(this.tabRows)
                .append(" labels=").append(this.compactTabs ? "compact" : "full")
                .append(" tabRight=").append(tabRight)
                .append(" tabRow=").append(this.tabButtons.isEmpty() ? 0
                        : this.tabButtons.get(0).getY())
                .append(" modeRight=").append(this.modeButton == null ? 0
                        : this.modeButton.getX() + this.modeButton.getWidth())
                .append(" predRight=").append(this.predictionButton == null ? 0
                        : this.predictionButton.getX() + this.predictionButton.getWidth())
                .append(" contentTop=").append(this.contentTop)
                .append(" titleY=").append(this.height - 8)
                .append(" statusY=").append(this.tab == Tab.AUTHOR
                        ? this.height - 20 : this.height - 44)
                .append(" noOverflow=").append(tabRight <= this.width - 6
                        && (this.modeButton == null
                                || this.modeButton.getX() + this.modeButton.getWidth()
                                        <= this.width - 6)
                        && (this.predictionButton == null
                                || this.predictionButton.getX() + this.predictionButton.getWidth()
                                        <= this.width - 6))
                .append(" plan320=").append(planReport(320, 180))
                .append(" plan1280=").append(planReport(1280, 720));
        if (this.tab == Tab.AUTOMATION && this.automationTab != null) {
            out.append(' ').append(this.automationTab.layoutSummary());
        }
        if (this.tab == Tab.SNAPSHOT && this.snapshotTab != null) {
            out.append(' ').append(this.snapshotTab.layoutSummary());
        }
        if (this.tab == Tab.SURGERY && this.surgeryTab != null) {
            out.append(' ').append(this.surgeryTab.layoutSummary());
        }
        if (this.tab == Tab.AUTHOR && this.authorList != null) {
            out.append(" authorList=").append(this.authorList.getX()).append(',')
                    .append(this.authorList.getY()).append(',')
                    .append(this.authorList.getWidth()).append('x')
                    .append(this.authorList.getHeight())
                    .append(" authorButtonsY=").append(this.height - 42);
        }
        return out.toString();
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(null);
    }

    /**
     * Opens a named tab and, for the tree tab, selects the entity root. Used by
     * the in-game proof so the framebuffer screenshots show the new surfaces
     * (entity root and the Patches tab with invalidation hooks) rather than the
     * spike-1 tree.
     */
    public void showForEvidence(String tabName, boolean selectEntity) {
        this.tab = switch (tabName) {
            case "search" -> Tab.SEARCH;
            case "patches" -> Tab.PATCHES;
            case "author" -> Tab.AUTHOR;
            case "automation" -> Tab.AUTOMATION;
            case "snapshot" -> Tab.SNAPSHOT;
            case "item" -> Tab.ITEM;
            case "trades" -> Tab.TRADES;
            case "surgery" -> Tab.SURGERY;
            default -> Tab.TREE;
        };
        applyTab();
        if (selectEntity && this.tab == Tab.TREE) {
            selectRoot("entity");
        }
    }

    /** Opens the Snapshot tab and selects a snapshot for the evidence screenshot. */
    public void showSnapshotForEvidence(String snapshotId) {
        showForEvidence("snapshot", false);
        if (this.snapshotTab != null) {
            this.snapshotTab.refresh();
            this.snapshotTab.selectForEvidence(snapshotId);
        }
    }

    /** Evidence hook: leaves the restore confirmation (the overwrite text) on screen. */
    public void prepareSnapshotRestoreForEvidence() {
        if (this.snapshotTab != null) {
            this.snapshotTab.prepareRestoreForEvidence();
        }
    }

    /** The Surgery tab object, for the evidence driver (warning + confirmation frame). */
    public dev.toolkit.client.surgery.SurgeryTab surgeryTab() {
        return this.surgeryTab;
    }

    /** Author-mode evidence: same screen, but the provenance/impact panel is on. */
    public void showAuthorForEvidence(String tabName) {        setAuthorModeForEvidence(true);
        showForEvidence(tabName, false);
    }

    /**
     * Forces the mode for an evidence frame. The mode is global, so without this
     * a screenshot taken after the Author view would still carry the author side
     * panel over the Automation/Snapshot content.
     */
    public void setAuthorModeForEvidence(boolean author) {
        if (this.authorMode == author) {
            return;
        }
        this.authorMode = author;
        if (this.modeButton != null) {
            this.modeButton.setMessage(Component.literal(modeLabel()));
        }
        this.authorSignature = "";
    }
}
