package dev.toolkit.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A deliberately plain scrollable row list, built on {@link AbstractWidget}
 * instead of the vanilla selection-list hierarchy. 26.2 rewrote screen rendering
 * ({@code extractRenderState}/{@code GuiGraphicsExtractor}), so a widget this
 * small is lower-risk than chasing that hierarchy; it still uses only vanilla
 * widgets and vanilla input events.
 */
public final class RowListWidget extends AbstractWidget {

    public record Row(String label, Object payload, int depth, boolean header) {}

    private static final int ROW_HEIGHT = 12;

    private final Font font;
    private final List<Row> rows = new ArrayList<>();
    private int scroll;
    private int selected = -1;
    private Consumer<Row> onSelect = row -> {};
    private Consumer<Row> onActivate = row -> {};
    /**
     * Optional per-row colour. The default is the historical gold/white pair;
     * screens that scan statuses set a resolver so the colour comes from one
     * palette ({@code UiColors}) and the words stay unchanged.
     */
    private java.util.function.ToIntFunction<Row> colorResolver =
            row -> row.header() ? 0xFFFFD060 : 0xFFE8E8E8;

    public RowListWidget(int x, int y, int width, int height, Font font) {
        super(x, y, width, height, Component.empty());
        this.font = font;
    }

    public void setOnSelect(Consumer<Row> listener) {
        this.onSelect = listener;
    }

    public void setOnActivate(Consumer<Row> listener) {
        this.onActivate = listener;
    }

    /** Sets a per-row text colour; the label text itself is never changed. */
    public void setColorResolver(java.util.function.ToIntFunction<Row> resolver) {
        this.colorResolver = resolver == null
                ? row -> row.header() ? 0xFFFFD060 : 0xFFE8E8E8 : resolver;
    }

    public void setRows(List<Row> newRows) {
        this.rows.clear();
        this.rows.addAll(newRows);
        this.scroll = Math.max(0, Math.min(this.scroll, this.maxScroll()));
    }

    public List<Row> rows() {
        return this.rows;
    }

    public void clearSelection() {
        this.selected = -1;
    }

    public Row selectedRow() {
        return this.selected >= 0 && this.selected < this.rows.size() ? this.rows.get(this.selected) : null;
    }

    private int visibleRows() {
        return Math.max(1, (this.getHeight() - 4) / ROW_HEIGHT);
    }

    private int maxScroll() {
        return Math.max(0, this.rows.size() - this.visibleRows());
    }

    @Override
    protected void updateWidgetNarration(net.minecraft.client.gui.narration.NarrationElementOutput output) {
        this.defaultButtonNarrationText(output);
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(this.getX(), this.getY(), this.getX() + this.getWidth(), this.getY() + this.getHeight(), 0xB0000000);
        int visible = this.visibleRows();
        for (int i = 0; i < visible; i++) {
            int index = this.scroll + i;
            if (index >= this.rows.size()) {
                break;
            }
            Row row = this.rows.get(index);
            int y = this.getY() + 2 + i * ROW_HEIGHT;
            boolean hovered = mouseX >= this.getX() && mouseX < this.getX() + this.getWidth()
                    && mouseY >= y && mouseY < y + ROW_HEIGHT;
            if (index == this.selected) {
                graphics.fill(this.getX() + 2, y - 1, this.getX() + this.getWidth() - 2, y + ROW_HEIGHT - 1, 0x804070C0);
            } else if (hovered) {
                graphics.fill(this.getX() + 2, y - 1, this.getX() + this.getWidth() - 2, y + ROW_HEIGHT - 1, 0x30FFFFFF);
            }
            String indent = row.depth() <= 0 ? "" : "  ".repeat(Math.min(row.depth(), 8));
            graphics.text(this.font, indent + row.label(), this.getX() + 5, y,
                    this.colorResolver.applyAsInt(row));
        }
        if (this.rows.isEmpty()) {
            graphics.text(this.font, I18n.s("toolkit.list.empty"), this.getX() + 5, this.getY() + 4,
                    0xFF909090);
        }
        if (this.maxScroll() > 0) {
            graphics.text(this.font, (this.scroll + 1) + "/" + (this.maxScroll() + 1),
                    this.getX() + this.getWidth() - 40, this.getY() + this.getHeight() - 11, 0xFF808080);
        }
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (!this.isActive() || !this.isMouseOver(event.x(), event.y())) {
            return false;
        }
        int index = this.scroll + (int) ((event.y() - this.getY() - 2) / ROW_HEIGHT);
        if (index < 0 || index >= this.rows.size()) {
            return false;
        }
        this.selected = index;
        Row row = this.rows.get(index);
        this.onSelect.accept(row);
        if (doubleClick) {
            this.onActivate.accept(row);
        }
        return true;
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        if (!this.isActive() || !this.isMouseOver(x, y)) {
            return false;
        }
        this.scroll = Math.max(0, Math.min(this.maxScroll(), this.scroll - (int) Math.signum(scrollY)));
        return true;
    }
}
