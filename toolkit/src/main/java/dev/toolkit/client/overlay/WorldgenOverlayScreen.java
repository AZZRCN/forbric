package dev.toolkit.client.overlay;

import dev.toolkit.client.I18n;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * The overlay control screen: one toggle per render layer, the legend, the data
 * source of every layer, the per-type ore counts of the replayed chunk and a
 * "what is at (x, y, z)?" query that reads the local replay.
 *
 * <p>This screen changes render flags and reads the replay's data. It sends no
 * packet and touches no world state. Every line that states a limit is a
 * translation key; the honesty strings exist in both languages.
 */
public final class WorldgenOverlayScreen extends Screen {

    private static final int COLOR_ORES = 0xFFFFC030;
    private static final int COLOR_STRUCTURE = 0xFF40A0FF;
    private static final int COLOR_SLIME = 0xFF40FF80;
    private static final int COLOR_BORDER = 0xFFB0B0B0;

    private static final int TOGGLE_TOP = 90;
    private static final int TOGGLE_STEP = 24;

    private EditBox query;
    private String queryResult = I18n.s("toolkit.overlay.query.hint");

    public WorldgenOverlayScreen() {
        super(I18n.c("toolkit.overlay.title"));
    }

    @Override
    protected void init() {
        int y = TOGGLE_TOP;
        addToggle("toolkit.overlay.toggle.ores", WorldgenOverlay.oresEnabled(),
                () -> WorldgenOverlay.setOres(!WorldgenOverlay.oresEnabled()), 10, y);
        addToggle("toolkit.overlay.toggle.structures", WorldgenOverlay.structuresEnabled(),
                () -> WorldgenOverlay.setStructures(!WorldgenOverlay.structuresEnabled()), 10,
                y + TOGGLE_STEP);
        addToggle("toolkit.overlay.toggle.slime", WorldgenOverlay.slimeEnabled(),
                () -> WorldgenOverlay.setSlime(!WorldgenOverlay.slimeEnabled()), 10,
                y + 2 * TOGGLE_STEP);
        addToggle("toolkit.overlay.toggle.borders", WorldgenOverlay.bordersEnabled(),
                () -> WorldgenOverlay.setBorders(!WorldgenOverlay.bordersEnabled()), 10,
                y + 3 * TOGGLE_STEP);
        this.addRenderableWidget(Button.builder(I18n.c("toolkit.overlay.allOn"),
                button -> {
                    WorldgenOverlay.setAll(true);
                    this.reopen();
                }).bounds(10, y + 4 * TOGGLE_STEP, 70, 20).build());
        this.addRenderableWidget(Button.builder(I18n.c("toolkit.overlay.allOff"),
                button -> {
                    WorldgenOverlay.setAll(false);
                    this.reopen();
                }).bounds(86, y + 4 * TOGGLE_STEP, 70, 20).build());

        int queryY = queryY();
        this.query = new EditBox(this.font, 10, queryY, 140, 18,
                I18n.c("toolkit.overlay.query.box"));
        this.query.setMaxLength(48);
        this.query.setValue("8 64 8");
        this.addRenderableWidget(this.query);
        this.addRenderableWidget(Button.builder(I18n.c("toolkit.overlay.query.button"),
                button -> this.queryResult = answer()).bounds(154, queryY, 90, 18).build());
        this.addRenderableWidget(Button.builder(I18n.c("toolkit.overlay.done"),
                button -> this.onClose()).bounds(10, this.height - 26, 70, 20).build());
    }

    private static int queryY() {
        return Math.min(TOGGLE_TOP + 4 * TOGGLE_STEP + 30, 360 - 110);
    }

    private static int sourcesY() {
        return Math.min(TOGGLE_TOP + 4 * TOGGLE_STEP + 62, 360 - 74);
    }

    private String answer() {
        String text = this.query == null ? "" : this.query.getValue().trim();
        String[] parts = text.split("[ ,]+");
        if (parts.length != 3) {
            return I18n.s("toolkit.overlay.query.expected");
        }
        try {
            int x = Integer.parseInt(parts[0]);
            int y = Integer.parseInt(parts[1]);
            int z = Integer.parseInt(parts[2]);
            return I18n.s("toolkit.overlay.query.answer", x, y, z,
                    WorldgenOverlay.queryAt(x, y, z));
        } catch (NumberFormatException failure) {
            return I18n.s("toolkit.overlay.query.notNumber", text);
        }
    }

    private void addToggle(String labelKey, boolean on, Runnable toggle, int x, int y) {
        Button button = Button.builder(I18n.c("toolkit.overlay.toggle.label",
                        I18n.s(labelKey), I18n.s(on ? "toolkit.overlay.on" : "toolkit.overlay.off")),
                ignored -> {
                    toggle.run();
                    this.reopen();
                }).bounds(x, y, 150, 20).build();
        this.addRenderableWidget(button);
    }

    private void reopen() {
        Minecraft.getInstance().gui.setScreen(new WorldgenOverlayScreen());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xE8101010);
        graphics.text(this.font, I18n.s("toolkit.overlay.header"), 10, 8, 0xFFFFC030);
        graphics.text(this.font, I18n.s("toolkit.overlay.line.1"), 10, 20, 0xFFE8E8E8);
        graphics.text(this.font, I18n.s("toolkit.overlay.line.2"), 10, 32, 0xFFB0B0B0);
        graphics.text(this.font, I18n.s("toolkit.overlay.line.3"), 10, 43, 0xFFB0B0B0);
        graphics.text(this.font, I18n.s("toolkit.overlay.line.4"), 10, 54, 0xFFB0B0B0);
        graphics.text(this.font, I18n.s("toolkit.overlay.line.5"), 10, 66, 0xFFFFA040);

        int right = 340;
        this.legend(graphics, right, 92);
        this.oreCounts(graphics, 424, 170);
        this.sources(graphics, 10, sourcesY());
        this.queryResult(graphics, 10, queryY() + 20);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    private void legend(GuiGraphicsExtractor graphics, int x, int y) {
        graphics.text(this.font, I18n.s("toolkit.overlay.legend"), x, y, 0xFFFFD060);
        swatch(graphics, x, y + 14, COLOR_ORES, I18n.s("toolkit.overlay.legend.ores"));
        swatch(graphics, x, y + 26, COLOR_STRUCTURE,
                I18n.s("toolkit.overlay.legend.structures"));
        swatch(graphics, x, y + 38, COLOR_SLIME, I18n.s("toolkit.overlay.legend.slime"));
        swatch(graphics, x, y + 50, COLOR_BORDER, I18n.s("toolkit.overlay.legend.border"));
    }

    private void oreCounts(GuiGraphicsExtractor graphics, int x, int y) {
        var replay = WorldgenOverlay.replay();
        graphics.text(this.font, I18n.s("toolkit.overlay.ore.heading"), x, y, 0xFFFFD060);
        if (replay == null) {
            graphics.text(this.font, I18n.s("toolkit.overlay.ore.noData"), x, y + 14,
                    0xFFFFA040);
            return;
        }
        graphics.text(this.font, I18n.s("toolkit.overlay.ore.chunk", replay.chunkX(),
                replay.chunkZ(), replay.oreTotal(), replay.oreCounts().size()), x, y + 14,
                0xFFE8E8E8);
        int line = 0;
        for (String summary : replay.oreSummaryLines()) {
            if (line >= 8) {
                graphics.text(this.font, I18n.s("toolkit.overlay.ore.more",
                        replay.oreSummaryLines().size() - line), x + 4, y + 28 + line * 10,
                        0xFFB0B0B0);
                break;
            }
            graphics.text(this.font, "  " + summary, x + 4, y + 28 + line * 10, 0xFFE8E8E8);
            line++;
        }
    }

    private void sources(GuiGraphicsExtractor graphics, int x, int y) {
        graphics.text(this.font, I18n.s("toolkit.overlay.sources.ores",
                WorldgenOverlay.DATA_SOURCE_ORES), x, y, 0xFFE8E8E8);
        graphics.text(this.font, "  " + WorldgenOverlay.statusLine(), x + 4, y + 10,
                0xFFB0B0B0);
        graphics.text(this.font, I18n.s("toolkit.overlay.sources.structures",
                WorldgenOverlay.DATA_SOURCE_STRUCTURES), x, y + 22, 0xFFE8E8E8);
        graphics.text(this.font, I18n.s("toolkit.overlay.sources.slime",
                WorldgenOverlay.DATA_SOURCE_SLIME), x, y + 32, 0xFFE8E8E8);
        graphics.text(this.font, I18n.s("toolkit.overlay.sources.borders",
                WorldgenOverlay.DATA_SOURCE_BORDERS), x, y + 42, 0xFFE8E8E8);
        var prediction = WorldgenOverlay.prediction();
        if (prediction != null && prediction.seed().present()) {
            graphics.text(this.font, I18n.s("toolkit.overlay.seed",
                    prediction.seed().value(), prediction.structures().size(),
                    prediction.elapsedMillis()), x, y + 54, 0xFFE8E8E8);
        } else if (Minecraft.getInstance().getSingleplayerServer() == null) {
            graphics.text(this.font, I18n.s("toolkit.overlay.remote"), x, y + 54, 0xFFFFA040);
        }
    }

    private void queryResult(GuiGraphicsExtractor graphics, int x, int y) {
        graphics.text(this.font, I18n.s("toolkit.overlay.query.result", this.queryResult),
                x, y, 0xFFFFD060);
    }

    private void swatch(GuiGraphicsExtractor graphics, int x, int y, int color, String label) {
        graphics.fill(x, y, x + 8, y + 8, color);
        graphics.text(this.font, label, x + 14, y, 0xFFE8E8E8);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
