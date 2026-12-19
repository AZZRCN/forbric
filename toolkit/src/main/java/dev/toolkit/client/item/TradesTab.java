package dev.toolkit.client.item;

import dev.toolkit.client.I18n;
import dev.toolkit.client.RowListWidget;
import dev.toolkit.client.UiColors;
import dev.toolkit.core.item.TradeEdit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.trading.MerchantOffer;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The Trades tab: a focused villager-offer editor on the integrated server.
 *
 * <p>It edits the offer under the cursor as a replacement (26.2's
 * {@code MerchantOffer} is immutable for costs and maximum uses), through
 * {@link VillagerTrades}, which inherits the toolkit's saved-form label and
 * read-only refusals. The tab states the boundaries it cannot cross: no
 * integrated server means no offer list to edit, and an already-open trade menu
 * keeps the offers it received until it is reopened.
 */
public final class TradesTab {

    private static final int STEP = 22;
    private static final int BAR = 18;

    private final Screen owner;
    private final Minecraft minecraft;
    private final Font font;
    private final List<AbstractWidget> widgets = new ArrayList<>();

    private int width;
    private int height;
    private int contentTop = 26;
    private VillagerTrades.Found found;
    private int selected = -1;
    private final List<MerchantOffer> offers = new ArrayList<>();
    private String status = I18n.s("toolkit.trades.status.ready");
    private int statusColor = UiColors.NEUTRAL;
    private String persistLine = I18n.s("toolkit.item.persist.none");

    private RowListWidget list;
    private EditBox costAId;
    private EditBox costACount;
    private EditBox costBId;
    private EditBox costBCount;
    private EditBox resultId;
    private EditBox resultCount;
    private EditBox uses;
    private EditBox maxUses;
    private EditBox xp;
    private EditBox price;
    private EditBox special;
    private Button applyButton;
    private Button resetButton;
    private Button outButton;
    private Button refreshButton;

    public TradesTab(Screen owner, Minecraft minecraft) {
        this.owner = owner;
        this.minecraft = minecraft;
        this.font = minecraft.font;
    }

    public List<AbstractWidget> widgets() {
        return this.widgets;
    }

    public void init(Consumer<AbstractWidget> add, int width, int height, int contentTop) {
        this.width = width;
        this.height = height;
        this.contentTop = contentTop;
        this.widgets.clear();
        int leftWidth = this.width / 2 - 16;
        int listTop = contentTop + 2;
        int listHeight = Math.max(40, height - listTop - 96);
        this.list = add(add, new RowListWidget(10, listTop, leftWidth, listHeight, this.font));
        this.list.setOnSelect(row -> {
            if (row.payload() instanceof Integer index) {
                select(index);
            }
        });
        int x = this.width / 2 + 6;
        int fieldWidth = this.width / 2 - 16;
        int y = contentTop + 14;
        this.costAId = add(add, box(fieldWidth - 56));
        this.costACount = add(add, box(50));
        this.costBId = add(add, box(fieldWidth - 56));
        this.costBCount = add(add, box(50));
        this.resultId = add(add, box(fieldWidth - 56));
        this.resultCount = add(add, box(50));
        this.uses = add(add, box((fieldWidth - 4) / 2));
        this.maxUses = add(add, box((fieldWidth - 4) / 2));
        this.xp = add(add, box((fieldWidth - 4) / 2));
        this.price = add(add, box((fieldWidth - 4) / 2));
        this.special = add(add, box(fieldWidth));
        this.applyButton = add(add, Button.builder(I18n.c("toolkit.trades.button.apply"),
                b -> apply()).bounds(x, 0, 80, BAR).build());
        this.resetButton = add(add, Button.builder(I18n.c("toolkit.trades.button.resetUses"),
                b -> bulk(TradeEdit.Bulk.RESET_USES)).bounds(x, 0, 90, BAR).build());
        this.outButton = add(add, Button.builder(I18n.c("toolkit.trades.button.outOfStock"),
                b -> bulk(TradeEdit.Bulk.OUT_OF_STOCK)).bounds(x, 0, 100, BAR).build());
        this.refreshButton = add(add, Button.builder(I18n.c("toolkit.trades.button.refresh"),
                b -> refresh()).bounds(x, 0, 80, BAR).build());
        layout();
    }

    private EditBox box(int width) {
        EditBox box = new EditBox(this.font, 0, 0, width, BAR, Component.empty());
        box.setMaxLength(160);
        return box;
    }

    private <T extends AbstractWidget> T add(Consumer<AbstractWidget> add, T widget) {
        add.accept(widget);
        this.widgets.add(widget);
        return widget;
    }

    private void layout() {
        int x = this.width / 2 + 6;
        int fieldWidth = this.width / 2 - 16;
        int y = this.contentTop + 14;
        place(this.costAId, x, y, fieldWidth - 56);
        place(this.costACount, x + fieldWidth - 52, y, 50);
        y += STEP;
        place(this.costBId, x, y, fieldWidth - 56);
        place(this.costBCount, x + fieldWidth - 52, y, 50);
        y += STEP;
        place(this.resultId, x, y, fieldWidth - 56);
        place(this.resultCount, x + fieldWidth - 52, y, 50);
        y += STEP;
        place(this.uses, x, y, (fieldWidth - 4) / 2);
        place(this.maxUses, x + (fieldWidth - 4) / 2 + 4, y, (fieldWidth - 4) / 2);
        y += STEP;
        place(this.xp, x, y, (fieldWidth - 4) / 2);
        place(this.price, x + (fieldWidth - 4) / 2 + 4, y, (fieldWidth - 4) / 2);
        y += STEP;
        place(this.special, x, y, fieldWidth);
        int buttonsY = Math.max(this.contentTop + 14, Math.min(this.height - 66, y + STEP));
        int buttonX = x;
        place(this.applyButton, buttonX, buttonsY, 80);
        place(this.resetButton, buttonX + 84, buttonsY, 90);
        place(this.outButton, buttonX, buttonsY + STEP, 100);
        place(this.refreshButton, buttonX + 104, buttonsY + STEP, 80);
    }

    private static void place(AbstractWidget widget, int x, int y, int width) {
        widget.setX(x);
        widget.setY(y);
        widget.setWidth(width);
        widget.setHeight(BAR);
    }

    public void applyVisibility(boolean visible) {
        for (AbstractWidget widget : this.widgets) {
            widget.visible = visible;
        }
    }

    public void refresh() {
        this.found = VillagerTrades.find(this.minecraft);
        this.offers.clear();
        this.selected = -1;
        List<RowListWidget.Row> rows = new ArrayList<>();
        if (this.found == null) {
            this.status = I18n.s(this.minecraft.getSingleplayerServer() == null
                    ? "toolkit.trades.status.remote" : "toolkit.trades.status.none");
            this.statusColor = UiColors.WARN;
        } else {
            this.offers.addAll(this.found.villager().getOffers());
            for (int i = 0; i < this.offers.size(); i++) {
                rows.add(new RowListWidget.Row(describe(this.offers.get(i), i), i, 0, false));
            }
            this.status = I18n.s("toolkit.trades.status.found", this.found.name(),
                    this.offers.size());
            this.statusColor = UiColors.NEUTRAL;
        }
        if (this.list != null) {
            this.list.setRows(rows);
        }
        fillBoxes(null);
    }

    private String describe(MerchantOffer offer, int index) {
        return "#" + index + "  " + offer.getBaseCostA().getCount() + "x "
                + offer.getBaseCostA().getItem().toString() + " -> "
                + offer.getResult().getCount() + "x " + offer.getResult().getItem().toString()
                + "  " + offer.getUses() + "/" + offer.getMaxUses();
    }

    private void select(int index) {
        if (index < 0 || index >= this.offers.size()) {
            return;
        }
        this.selected = index;
        fillBoxes(VillagerTrades.read(this.offers.get(index), index));
    }

    private void fillBoxes(TradeEdit edit) {
        if (edit == null) {
            for (EditBox box : List.of(this.costAId, this.costACount, this.costBId,
                    this.costBCount, this.resultId, this.resultCount, this.uses,
                    this.maxUses, this.xp, this.price, this.special)) {
                box.setValue("");
            }
            return;
        }
        this.costAId.setValue(edit.costAItem());
        this.costACount.setValue(Integer.toString(edit.costACount()));
        this.costBId.setValue(edit.costBItem());
        this.costBCount.setValue(Integer.toString(edit.costBCount()));
        this.resultId.setValue(edit.resultItem());
        this.resultCount.setValue(Integer.toString(edit.resultCount()));
        this.uses.setValue(Integer.toString(edit.uses()));
        this.maxUses.setValue(Integer.toString(edit.maxUses()));
        this.xp.setValue(Integer.toString(edit.xp()));
        this.price.setValue(edit.priceMultiplier());
        this.special.setValue(Integer.toString(edit.specialPriceDiff()));
    }

    private TradeEdit readBoxes() {
        TradeEdit edit = new TradeEdit().setOfferIndex(this.selected)
                .setCostAItem(this.costAId.getValue())
                .setCostACount(parseInt(this.costACount.getValue(), 1))
                .setCostBItem(this.costBId.getValue())
                .setCostBCount(parseInt(this.costBCount.getValue(), 1))
                .setResultItem(this.resultId.getValue())
                .setResultCount(parseInt(this.resultCount.getValue(), 1))
                .setUses(parseInt(this.uses.getValue(), 0))
                .setMaxUses(parseInt(this.maxUses.getValue(), 4))
                .setXp(parseInt(this.xp.getValue(), 1))
                .setPriceMultiplier(this.price.getValue())
                .setSpecialPriceDiff(parseInt(this.special.getValue(), 0));
        return edit;
    }

    private static int parseInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (RuntimeException bad) {
            return fallback;
        }
    }

    private void apply() {
        if (this.selected < 0) {
            this.status = I18n.s("toolkit.trades.status.selectFirst");
            this.statusColor = UiColors.WARN;
            return;
        }
        VillagerTrades.Outcome outcome = VillagerTrades.apply(this.minecraft, this.found,
                readBoxes());
        show(outcome);
    }

    private void bulk(TradeEdit.Bulk action) {
        VillagerTrades.Outcome outcome = VillagerTrades.bulk(this.minecraft, this.found, action);
        show(outcome);
        refresh();
    }

    private void show(VillagerTrades.Outcome outcome) {
        if (!outcome.ok()) {
            List<String> lines = new ArrayList<>();
            for (TradeEdit.Problem problem : outcome.problems()) {
                lines.add(I18n.s(problem.key(),
                        problem.detail() == null ? "" : problem.detail()));
            }
            this.status = String.join("  |  ", lines);
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.persistLine = outcome.persistenceLine();
        this.status = I18n.s("toolkit.trades.status.written");
        this.statusColor = UiColors.OK;
    }

    public void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int x = this.width / 2 + 6;
        int y = this.contentTop + 4;
        graphics.text(this.font, trim(I18n.s("toolkit.trades.header", this.found == null
                ? I18n.s("toolkit.trades.none") : this.found.name()), this.width / 2 - 16),
                x, y, UiColors.HEADING);
        int fieldWidth = this.width / 2 - 16;
        int row = this.contentTop + 14;
        label(graphics, "toolkit.trades.label.costA", x, row - 9);
        row += STEP;
        label(graphics, "toolkit.trades.label.costB", x, row - 9);
        row += STEP;
        label(graphics, "toolkit.trades.label.result", x, row - 9);
        row += STEP;
        label(graphics, "toolkit.trades.label.uses", x, row - 9);
        row += STEP;
        label(graphics, "toolkit.trades.label.xp", x, row - 9);
        row += STEP;
        label(graphics, "toolkit.trades.label.special", x, row - 9);
        row += STEP + 2;
        int notesY = this.list == null ? this.height - 60
                : this.list.getY() + this.list.getHeight() + 4;
        String[] notes = {
                I18n.s("toolkit.trades.note.server"),
                I18n.s("toolkit.trades.note.reopen"),
                I18n.s("toolkit.trades.note.bulk")
        };
        for (String note : notes) {
            if (notesY > this.height - 40) {
                break;
            }
            graphics.text(this.font, trim(note, this.width / 2 - 16), 10, notesY, UiColors.MUTED);
            notesY += 10;
        }
        graphics.text(this.font, trim(this.status, this.width - 20), 10,
                this.height - 21, this.statusColor);
        graphics.text(this.font, trim(this.persistLine, this.width - 20), 10,
                this.height - 10, UiColors.NEUTRAL);
        graphics.text(this.font, trim(I18n.s("toolkit.trades.list", this.list == null
                ? 0 : this.list.rows().size()), this.width / 2 - 16), 10,
                this.contentTop - 10, UiColors.HEADING);
    }

    private void label(GuiGraphicsExtractor graphics, String key, int x, int y) {
        graphics.text(this.font, I18n.s(key), x, y, UiColors.NEUTRAL);
    }

    public String layoutSummary() {
        return "trades contentTop=" + this.contentTop + " found=" + (this.found != null)
                + " offers=" + this.offers.size() + " selected=" + this.selected;
    }

    private String trim(String text, int width) {
        if (text == null) {
            return "";
        }
        if (this.font.width(text) <= width) {
            return text;
        }
        return this.font.plainSubstrByWidth(text, width - 6) + "...";
    }
}
