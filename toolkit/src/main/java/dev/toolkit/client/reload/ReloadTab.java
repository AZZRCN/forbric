package dev.toolkit.client.reload;

import dev.toolkit.client.I18n;
import dev.toolkit.client.UiColors;
import dev.toolkit.core.reload.ReloadTargeting;
import dev.toolkit.core.reload.ResourceDependencyMap;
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
import java.util.function.Consumer;

/**
 * The Reload tab: what a full reload costs on this machine, what the observed
 * dependency map knows, and a button that re-runs only the affected listeners.
 *
 * <p>Every number here is a measurement taken by {@link ReloadService}; the tab
 * never prints an estimate. The fallback reason is shown verbatim, in the warning
 * colour, because "it fell back" without the reason would be exactly the kind of
 * unexplained behaviour this lane exists to avoid.
 */
public final class ReloadTab {

    private final Screen owner;
    private final Minecraft minecraft;
    private final Font font;
    private final List<AbstractWidget> widgets = new ArrayList<>();

    private EditBox changedPaths;
    private Button targetedButton;
    private Button fullButton;
    private Button mapButton;
    private Button unknownButton;
    private int width;
    private int height;
    private int contentTop = 26;
    private String status = I18n.s("toolkit.reload.status.initial");

    public ReloadTab(Screen owner, Minecraft minecraft) {
        this.owner = owner;
        this.minecraft = minecraft;
        this.font = minecraft.font;
    }

    public List<AbstractWidget> widgets() {
        return this.widgets;
    }

    public void applyVisibility(boolean visible) {
        for (AbstractWidget widget : this.widgets) {
            widget.visible = visible;
        }
        if (visible) {
            this.targetedButton.active = !ReloadService.busy();
            this.fullButton.active = !ReloadService.busy();
            this.mapButton.active = !ReloadService.busy();
            this.unknownButton.active = !ReloadService.busy();
        }
    }

    public void init(Consumer<AbstractWidget> add, int width, int height, int contentTop) {
        this.width = width;
        this.height = height;
        this.contentTop = contentTop;
        this.widgets.clear();

        int top = contentTop + 2;
        // Opaque panel first, so it paints under this tab's own widgets and over
        // anything another tab left behind.
        add(add, new Panel(4, contentTop, width - 8, Math.max(40, height - 70 - contentTop)));
        int buttonWidth = Math.min(150, Math.max(96, width / 4));
        int editWidth = Math.max(110, width - 20 - buttonWidth - 4);
        this.changedPaths = new EditBox(this.font, 10, top, editWidth, 18,
                I18n.c("toolkit.reload.hint.changed"));
        this.changedPaths.setMaxLength(512);
        this.changedPaths.setValue("minecraft:lang/en_gb.json");
        add(add, this.changedPaths);
        this.targetedButton = add(add, Button.builder(I18n.c("toolkit.reload.button.targeted"),
                button -> runTargeted()).bounds(10 + editWidth + 4, top, buttonWidth, 18).build());

        int rowTwo = top + 22;
        this.fullButton = add(add, Button.builder(I18n.c("toolkit.reload.button.full"),
                button -> measureFull()).bounds(10, rowTwo, 130, 18).build());
        this.mapButton = add(add, Button.builder(I18n.c("toolkit.reload.button.map"),
                button -> buildMap()).bounds(144, rowTwo, 100, 18).build());
        this.unknownButton = add(add, Button.builder(I18n.c("toolkit.reload.button.fallback"),
                button -> demoFallback()).bounds(248, rowTwo, 130, 18).build());

        refresh();
    }

    private <T extends AbstractWidget> T add(Consumer<AbstractWidget> add, T widget) {
        add.accept(widget);
        this.widgets.add(widget);
        return widget;
    }

    /** Opaque backdrop so no other tab's widget can show through the text block. */
    private static final class Panel extends AbstractWidget {
        Panel(int x, int y, int width, int height) {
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
        if (ReloadService.busy()) {
            this.status = ReloadService.status();
        }
        if (this.targetedButton == null) {
            return;
        }
        boolean busy = ReloadService.busy();
        this.targetedButton.active = !busy;
        this.fullButton.active = !busy;
        this.mapButton.active = !busy;
        this.unknownButton.active = !busy;
    }

    private void measureFull() {
        this.status = I18n.s("toolkit.reload.status.measuring");
        ReloadService.measureBaseline(this.minecraft).whenComplete((full, failure) -> {
            if (failure != null) {
                this.status = I18n.s("toolkit.reload.status.fullFailed",
                        ReloadService.message(failure));
            } else {
                this.status = full.line() + "  " + I18n.s("toolkit.reload.status.split");
            }
            refresh();
        });
    }

    private void buildMap() {
        this.status = I18n.s("toolkit.reload.status.building");
        ReloadService.buildMap(this.minecraft).whenComplete((build, failure) -> {
            if (failure != null) {
                this.status = I18n.s("toolkit.reload.status.mapFailed",
                        ReloadService.message(failure));
            } else {
                this.status = build.line() + "  " + I18n.s("toolkit.reload.status.mapObserved");
            }
            refresh();
        });
    }

    private void runTargeted() {
        ResourceDependencyMap map = ReloadService.lastMap() == null
                ? null : ReloadService.lastMap().map();
        List<String> changed = List.of(this.changedPaths.getValue().split("[,;\\s]+"));
        this.status = I18n.s("toolkit.reload.status.targeted");
        ReloadService.targeted(this.minecraft, changed, map).whenComplete((result, failure) -> {
            if (failure != null) {
                this.status = I18n.s("toolkit.reload.status.targetedFailed",
                        ReloadService.message(failure));
            } else {
                this.status = result.line();
            }
            refresh();
        });
    }

    /**
     * Seeds the changed set with a path no listener ever read, so the fallback is
     * demonstrable in the UI: the reason is printed and a full reload is measured.
     */
    private void demoFallback() {
        this.changedPaths.setValue("minecraft:reload_proof/never_observed_resource.json");
        this.status = I18n.s("toolkit.reload.status.demoFallback");
        runTargeted();
    }

    // ------------------------------------------------------------------- render

    public void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int y = this.contentTop + 50;
        ReloadService.FullReload full = ReloadService.baselineFull();
        ReloadService.FullReload lastFull = ReloadService.lastFull();
        ReloadService.MapBuild map = ReloadService.lastMap();
        ReloadService.TargetReload target = ReloadService.lastTargeted();

        String fullLine;
        if (full == null) {
            fullLine = I18n.s("toolkit.reload.line.fullNone");
        } else {
            fullLine = I18n.s("toolkit.reload.line.full", full.totalMs(), full.prepareMs(),
                    full.applyMs(), full.listenerCount());
            if (lastFull != null && lastFull != full) {
                fullLine += "  " + I18n.s("toolkit.reload.line.lastFull", lastFull.totalMs());
            }
        }
        y = draw(graphics, fullLine, y, full == null ? UiColors.MUTED
                : UiColors.reload(UiColors.ReloadKind.FULL));
        if (map == null) {
            y = draw(graphics, I18n.s("toolkit.reload.line.mapNone"), y, UiColors.MUTED);
        } else {
            y = draw(graphics, I18n.s("toolkit.reload.line.map", map.listeners(),
                    map.resources(), map.edges(), map.buildMs()), y, UiColors.NEUTRAL);
            ResourceDependencyMap dependencyMap = map.map();
            if (dependencyMap != null && dependencyMap.unattributedReads() > 0) {
                y = draw(graphics, I18n.s("toolkit.reload.line.mapUnattributed",
                        dependencyMap.unattributedReads()), y, UiColors.WARN);
            }
        }
        if (target == null) {
            y = draw(graphics, I18n.s("toolkit.reload.line.targetNone"), y, UiColors.MUTED);
        } else if (target.fallback()) {
            y = draw(graphics, I18n.s("toolkit.reload.line.fallback", target.wallMs()), y,
                    UiColors.reload(UiColors.ReloadKind.FALLBACK));
        } else {
            String suffix = target.comparisonFullMs() > 0
                    ? I18n.s("toolkit.reload.line.fullWas", target.comparisonFullMs()) : "";
            y = draw(graphics, I18n.s("toolkit.reload.line.target", target.wallMs(),
                    target.run().size(), target.totalListeners(), suffix), y,
                    UiColors.reload(UiColors.ReloadKind.TARGETED));
            y = draw(graphics, I18n.s("toolkit.reload.line.ran", join(target.run())), y,
                    UiColors.NEUTRAL);
            if (!target.conservativeIncludes().isEmpty()) {
                y = draw(graphics, I18n.s("toolkit.reload.line.included",
                        join(target.conservativeIncludes())), y, UiColors.WARN);
            }
            y = draw(graphics, I18n.s("toolkit.reload.line.skipped",
                    target.skipped().size(), join(target.skipped())), y, UiColors.MUTED);
        }
        ReloadService.TargetReload fallback = ReloadService.lastFallback();
        if (fallback != null) {
            y = draw(graphics, I18n.s("toolkit.reload.line.fallbackReason", fallback.reason()),
                    y, UiColors.WARN);
        }
        y += 4;
        y = draw(graphics, I18n.s("toolkit.reload.line.changed", target == null
                ? this.changedPaths.getValue() : join(target.changed())), y, UiColors.NEUTRAL);

        int bottom = this.height - 30;
        int lineHeight = 11;
        int room = Math.max(1, (bottom - y) / lineHeight);
        List<String> notes = new ArrayList<>();
        notes.add(I18n.s("toolkit.reload.note.1"));
        notes.add(I18n.s("toolkit.reload.note.2"));
        notes.add(I18n.s("toolkit.reload.note.3"));
        notes.add(I18n.s("toolkit.reload.note.4"));
        notes.add(I18n.s("toolkit.reload.note.5"));
        for (int i = 0; i < Math.min(notes.size(), room); i++) {
            y = draw(graphics, notes.get(i), y, UiColors.MUTED);
        }
        // The service owns the live status (it also advances while the proof driver
        // is the one pressing the buttons), so the tab shows that, not a stale hint.
        graphics.text(this.font, trim(ReloadService.status(), this.width - 24), 10,
                this.height - 24, UiColors.WARN);
    }

    private int draw(GuiGraphicsExtractor graphics, String text, int y, int colour) {
        graphics.text(this.font, trim(text, this.width - 24), 10, y, colour);
        return y + 11;
    }

    private String join(List<String> names) {
        String text = String.join(", ", names);
        return trim(text, this.width - 40);
    }

    private String trim(String text, int maxWidth) {
        if (text == null) {
            return "";
        }
        if (this.font.width(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "...";
        for (int end = text.length(); end > 0; end--) {
            String candidate = text.substring(0, end) + ellipsis;
            if (this.font.width(candidate) <= maxWidth) {
                return candidate;
            }
        }
        return ellipsis;
    }
}
