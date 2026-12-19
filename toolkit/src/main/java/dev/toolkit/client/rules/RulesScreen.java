package dev.toolkit.client.rules;

import dev.toolkit.client.I18n;
import dev.toolkit.client.RowListWidget;
import dev.toolkit.client.UiColors;
import dev.toolkit.core.rules.Rule;
import dev.toolkit.core.rules.RuleEngine;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * The rules toggle list. One row per rule showing the state and the severity
 * badge at a glance; the selected rule's full description, REMOTE-server note,
 * actual reach and the badge legend are shown below.
 *
 * <p>The global kill switch is always visible at the top, and the HUD indicator
 * in {@link RulesClient} stays on screen while the world is loaded.
 *
 * <p>Every label is a translation key (see {@code assets/toolkit/lang/}); the
 * rule title/description/remote note are keyed by the rule id, so the catalog
 * stays the single source of rule metadata and the GUI stays translatable.
 */
public final class RulesScreen extends Screen {

    private final RuleEngine engine;
    private RowListWidget list;
    private Button killButton;
    private Button toggleButton;
    private Rule selected;
    private String status = I18n.s("toolkit.rules.status.default");

    public RulesScreen(RuleEngine engine) {
        super(I18n.c("toolkit.rules.title"));
        this.engine = engine;
    }

    @Override
    protected void init() {
        // The default GUI scale on a 1280x720 window is 3, so this screen only has
        // ~427x240 logical pixels. Fixed x=392 buttons were clipped there; every
        // horizontal position below is derived from the real width.
        int gap = 6;
        int buttonWidth = Math.max(80, (this.width - 20 - 2 * gap) / 3);
        this.killButton = Button.builder(killLabel(), button -> {
            this.engine.setKillSwitch(!this.engine.killSwitch());
            button.setMessage(killLabel());
            this.status = this.engine.killSwitch()
                    ? I18n.s("toolkit.rules.status.kill.on")
                    : I18n.s("toolkit.rules.status.kill.off");
            rebuild();
        }).bounds(10, 30, buttonWidth, 20).build();
        this.addRenderableWidget(this.killButton);

        Button toggle = Button.builder(I18n.c("toolkit.rules.toggle"), button -> toggleSelected())
                .bounds(10 + buttonWidth + gap, 30, buttonWidth, 20).build();
        this.addRenderableWidget(toggle);
        this.toggleButton = toggle;

        Button reload = Button.builder(I18n.c("toolkit.rules.reload"), button -> {
            this.engine.load();
            this.selected = null;
            this.status = I18n.s("toolkit.rules.status.reloaded", this.engine.configPath());
            rebuild();
        }).bounds(10 + 2 * (buttonWidth + gap), 30, buttonWidth, 20).build();
        this.addRenderableWidget(reload);

        this.list = this.addRenderableWidget(new RowListWidget(10, 54, this.width - 20,
                Math.max(60, Math.min(250, this.height - 146)), this.font));
        this.list.setOnSelect(row -> {
            if (row.payload() instanceof Rule rule) {
                this.selected = rule;
                this.status = title(rule) + ": " + description(rule);
            }
        });
        this.list.setOnActivate(row -> toggleSelected());
        this.list.setColorResolver(row -> row.payload() instanceof Rule rule
                ? UiColors.badge(rule.badge()) : UiColors.HEADING);
        rebuild();
    }

    private Component killLabel() {
        return I18n.c(this.engine.killSwitch()
                ? "toolkit.rules.kill.on" : "toolkit.rules.kill.off");
    }

    private void toggleSelected() {
        if (this.selected == null) {
            this.status = I18n.s("toolkit.rules.status.select.first");
            return;
        }
        Rule rule = this.selected;
        if (this.engine.killSwitch() && !rule.enabled()) {
            this.status = I18n.s("toolkit.rules.status.kill.blocks");
            return;
        }
        this.engine.toggle(rule.id());
        this.status = I18n.s("toolkit.rules.status.toggled", title(rule),
                I18n.s(rule.enabled() ? "toolkit.rules.state.on" : "toolkit.rules.state.off"),
                I18n.s(rule.badge().key()), I18n.s(rule.reach().key()));
        rebuild();
    }

    /**
     * Rule metadata is keyed by the rule id: the catalog keeps the single source
     * of ids, badges and reach, while every language provides its own title,
     * description and REMOTE-server note.
     */
    private static String title(Rule rule) {
        return I18n.s("toolkit.rule." + rule.id() + ".title");
    }

    private static String description(Rule rule) {
        return I18n.s("toolkit.rule." + rule.id() + ".desc");
    }

    private static String remoteNote(Rule rule) {
        return I18n.s("toolkit.rule." + rule.id() + ".remote");
    }

    private void rebuild() {
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (Rule rule : this.engine.rules()) {
            String state = I18n.s(rule.enabled() ? "toolkit.rules.state.on" : "toolkit.rules.state.off");
            String suffix = rule.enabled() && this.engine.killSwitch()
                    ? I18n.s("toolkit.rules.suffix.cleared") : "";
            rows.add(new RowListWidget.Row(
                    I18n.s("toolkit.rules.row", rule.badge().compact(), state, title(rule),
                            I18n.s(rule.reach().key())) + suffix,
                    rule, 0, false));
        }
        this.list.setRows(rows);
        if (this.killButton != null) {
            this.killButton.setMessage(killLabel());
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xE8101010);
        // The legend must state the DIRECTION of each promise: LOCK is "no effect
        // remotely", not a stronger flavour of WARN. The badge words stay as the
        // stable tokens the offline proof asserts on; colour is added per segment
        // and is never the only channel.
        drawLegend(graphics);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);

        int listBottom = this.list == null ? 54 : this.list.getY() + this.list.getHeight();
        int y = listBottom + 6;
        if (this.selected != null) {
            Rule rule = this.selected;
            graphics.text(this.font, title(rule) + "  [" + I18n.s(rule.badge().key()) + "]",
                    10, y, UiColors.badge(rule.badge()));
            graphics.text(this.font, I18n.s("toolkit.rules.what", description(rule)),
                    10, y + 11, UiColors.NEUTRAL);
            int used = wrapped(graphics, I18n.s("toolkit.rules.remote", remoteNote(rule)),
                    10, y + 22, this.width - 20, UiColors.badge(rule.badge()), 3);
            graphics.text(this.font, I18n.s("toolkit.rules.reach",
                            I18n.s(rule.reach().key()),
                            rule.attributes().isEmpty()
                                    ? I18n.s("toolkit.rules.applied.hook")
                                    : I18n.s("toolkit.rules.applied.modifiers",
                                            rule.attributes().size())),
                    10, y + 22 + used * 10, UiColors.NEUTRAL);
        } else {
            graphics.text(this.font, I18n.s("toolkit.rules.select"), 10, y, UiColors.MUTED);
        }

        int active = this.engine.activeCount();
        graphics.text(this.font, I18n.s("toolkit.rules.active", active, this.engine.configPath()),
                10, this.height - 34, UiColors.NEUTRAL);
        graphics.text(this.font, trim(this.status, this.width - 20), 10, this.height - 22,
                UiColors.OK);
        graphics.text(this.font, I18n.s("toolkit.rules.footer"),
                10, this.height - 10, UiColors.MUTED);
    }

    /**
     * Draws the two legend lines with each badge segment in its own colour. The
     * text is split only on the {@code |} separator, so the words (and the
     * translation) are unchanged; colour is additive.
     */
    private void drawLegend(GuiGraphicsExtractor graphics) {
        drawLegendLine(graphics, I18n.s("toolkit.rules.legend.1"), 10, 10,
                new int[]{UiColors.OK, UiColors.WARN});
        drawLegendLine(graphics, I18n.s("toolkit.rules.legend.2"), 10, 20,
                new int[]{UiColors.LOCK, UiColors.MOD});
    }

    private void drawLegendLine(GuiGraphicsExtractor graphics, String text, int x, int y,
            int[] colors) {
        String[] parts = text.split("\\|");
        int cursor = x;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            graphics.text(this.font, part, cursor, y,
                    colors.length == 0 ? UiColors.NEUTRAL : colors[i % colors.length]);
            cursor += this.font.width(part);
            if (i + 1 < parts.length) {
                graphics.text(this.font, " | ", cursor, y, UiColors.MUTED);
                cursor += this.font.width(" | ");
            }
        }
    }

    /**
     * Draws word-wrapped text and returns the number of lines used (bounded).
     * Wrapping is measured in pixels, so a language without spaces (Chinese)
     * wraps at character boundaries instead of running off the screen.
     */
    private int wrapped(GuiGraphicsExtractor graphics, String text, int x, int y, int width,
            int color, int maxLines) {
        List<String> lines = wrap(text, Math.max(20, width));
        int shown = 0;
        for (String line : lines) {
            if (shown >= maxLines) {
                break;
            }
            graphics.text(this.font, line, x, y + shown * 10, color);
            shown++;
        }
        return shown;
    }

    private List<String> wrap(String text, int width) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        StringBuilder line = new StringBuilder();
        int lineWidth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            int chWidth = this.font.width(String.valueOf(ch));
            if (lineWidth + chWidth > width && line.length() > 0) {
                // Prefer the last space so English words stay whole; Chinese has
                // no spaces, so fall back to the character boundary.
                int breakAt = line.lastIndexOf(" ");
                if (breakAt > line.length() / 2) {
                    String rest = line.substring(breakAt + 1);
                    lines.add(line.substring(0, breakAt));
                    line.setLength(0);
                    line.append(rest);
                    lineWidth = this.font.width(line.toString());
                } else {
                    lines.add(line.toString());
                    line.setLength(0);
                    lineWidth = 0;
                }
            }
            line.append(ch);
            lineWidth += chWidth;
        }
        if (line.length() > 0) {
            lines.add(line.toString());
        }
        return lines;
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

    /**
     * Programmatic selection for the evidence run: the restart proof screenshots
     * the screen with a row selected so the badge legend and the per-rule remote
     * note are both visible in the artifact. Not used by player input.
     */
    public void selectForEvidence(String ruleId) {
        for (Rule rule : this.engine.rules()) {
            if (rule.id().equals(ruleId)) {
                this.selected = rule;
                this.status = title(rule) + ": " + description(rule);
                break;
            }
        }
        if (this.list != null) {
            rebuild();
        }
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(null);
    }
}
