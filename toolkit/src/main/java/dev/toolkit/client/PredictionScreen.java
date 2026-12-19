package dev.toolkit.client;

import dev.toolkit.core.predict.EnchantEntry;
import dev.toolkit.core.predict.EnchantOffer;
import dev.toolkit.core.predict.LootItem;
import dev.toolkit.core.predict.Prediction;
import dev.toolkit.core.predict.SeedSource;
import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.DataScope;
import dev.toolkit.core.worldpredict.WorldPredict;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.BlockHitResult;

import java.util.ArrayList;
import java.util.List;

/**
 * The Prediction tab: what the game's own logic would produce, before it
 * happens, plus the "server data" view of what the server already sent.
 *
 * <p>The screen is pure observation: opening it, refreshing it and switching
 * sub-tabs send no packet and change no world state. The only inputs are the
 * live menu, the live client level and (in singleplayer) the integrated server
 * of this same process.
 *
 * <p>The prediction model and the game-facing replay live outside the screen;
 * every label here is resolved through {@link I18n} so the honesty lines carry
 * the same strength in every language.
 */
public final class PredictionScreen extends Screen {

    /** Which prediction subject the tab shows. */
    public enum Tab {
        ENCHANTING("toolkit.prediction.tab.enchanting", "toolkit.prediction.subject.enchanting"),
        CONTAINER("toolkit.prediction.tab.container", "toolkit.prediction.subject.container.tab"),
        SERVER_DATA("toolkit.prediction.tab.server", "toolkit.prediction.subject.server"),
        WORLD("toolkit.prediction.tab.world", "toolkit.prediction.subject.world");

        private final String key;
        private final String subjectKey;

        Tab(String key, String subjectKey) {
            this.key = key;
            this.subjectKey = subjectKey;
        }

        public String key() {
            return this.key;
        }

        public String subjectKey() {
            return this.subjectKey;
        }

        public String label() {
            return I18n.s(this.key);
        }
    }

    private static final int CONTENT_TOP = 58;
    private static final int LINE_HEIGHT = 11;
    /** Marks a body line as a heading; stripped before drawing. */
    private static final String HEADING = "##";

    private Tab tab;
    private final BlockPos target;
    private Prediction prediction;
    private ServerDataView.View serverView;
    private WorldPredict world;
    private int worldRadius = WorldPredict.DEFAULT_RADIUS;
    private boolean forceWorld;
    private List<String> body = List.of();
    private int page;
    private int ticks;
    private Button enchantButton;
    private Button lootButton;
    private Button serverButton;
    private Button worldButton;
    private Button prevButton;
    private Button nextButton;

    public PredictionScreen() {
        this(Tab.ENCHANTING, null);
    }

    public PredictionScreen(Tab tab) {
        this(tab, null);
    }

    public PredictionScreen(Tab tab, BlockPos target) {
        super(I18n.c("toolkit.prediction.title"));
        this.tab = tab;
        this.target = target;
    }

    @Override
    protected void init() {
        int y = 28;
        int width = Math.max(70, (this.width - 60) / 5);
        this.enchantButton = Button.builder(I18n.c("toolkit.prediction.tab.enchanting"),
                button -> switchTo(Tab.ENCHANTING)).bounds(10, y, width, 20).build();
        this.lootButton = Button.builder(I18n.c("toolkit.prediction.tab.container"),
                button -> switchTo(Tab.CONTAINER)).bounds(10 + width + 5, y, width, 20).build();
        this.serverButton = Button.builder(I18n.c("toolkit.prediction.tab.server"),
                button -> switchTo(Tab.SERVER_DATA)).bounds(10 + 2 * (width + 5), y, width, 20).build();
        this.worldButton = Button.builder(I18n.c("toolkit.prediction.tab.world"),
                button -> switchTo(Tab.WORLD)).bounds(10 + 3 * (width + 5), y, width, 20).build();
        Button refresh = Button.builder(I18n.c("toolkit.prediction.refresh"), button -> refresh())
                .bounds(10 + 4 * (width + 5), y,
                        Math.max(50, this.width - 20 - 4 * (width + 5)), 20).build();
        this.addRenderableWidget(this.enchantButton);
        this.addRenderableWidget(this.lootButton);
        this.addRenderableWidget(this.serverButton);
        this.addRenderableWidget(this.worldButton);
        this.addRenderableWidget(refresh);

        int pageY = this.height - 36;
        this.prevButton = Button.builder(I18n.c("toolkit.prediction.prev"), button -> turnPage(-1))
                .bounds(10, pageY, 80, 18).build();
        this.nextButton = Button.builder(I18n.c("toolkit.prediction.next"), button -> turnPage(1))
                .bounds(95, pageY, 80, 18).build();
        this.addRenderableWidget(this.prevButton);
        this.addRenderableWidget(this.nextButton);

        recompute();
    }

    private void switchTo(Tab next) {
        this.tab = next;
        this.page = 0;
        if (next == Tab.WORLD) {
            this.forceWorld = true;
        }
        recompute();
    }

    /** Refresh re-runs the world scan as well; the other tabs recompute anyway. */
    private void refresh() {
        this.forceWorld = true;
        recompute();
    }

    private void turnPage(int direction) {
        this.page = Math.max(0, this.page + direction);
        int size = pageSize();
        int pages = Math.max(1, (this.body.size() + size - 1) / size);
        if (this.page >= pages) {
            this.page = pages - 1;
        }
    }

    @Override
    public void tick() {
        // A prediction is a snapshot, not a stream: refresh twice a second, and
        // only while the screen is open.
        if (++this.ticks % 20 == 0) {
            recompute();
        }
    }

    /** Recomputes the current subject. Never throws: an error becomes unavailable. */
    public void recompute() {
        try {
            if (this.minecraft == null || this.minecraft.player == null || this.minecraft.level == null) {
                this.prediction = Prediction.unavailable(I18n.s(this.tab.subjectKey()),
                        DataScope.ABSENT, List.of(I18n.s("toolkit.prediction.missing.world")));
                this.serverView = null;
                this.world = null;
            } else if (this.tab == Tab.WORLD) {
                this.prediction = null;
                this.serverView = null;
                this.world = WorldPredictService.predict(this.minecraft, this.worldRadius, this.forceWorld);
                this.forceWorld = false;
            } else if (this.tab == Tab.SERVER_DATA) {
                this.prediction = null;
                this.world = null;
                this.serverView = ServerDataView.read(this.minecraft, targetPosition(this.minecraft));
            } else if (this.tab == Tab.ENCHANTING) {
                this.prediction = PredictionService.enchant(this.minecraft);
                this.serverView = null;
                this.world = null;
            } else {
                this.prediction = containerPrediction(this.minecraft);
                this.serverView = null;
                this.world = null;
            }
        } catch (Throwable failure) {
            this.prediction = Prediction.unavailable(I18n.s(this.tab.subjectKey()),
                    DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.replay", String.valueOf(failure))));
            this.serverView = null;
            this.world = null;
        }
        this.body = this.serverView != null ? this.serverView.lines()
                : this.world != null ? worldLines(this.world)
                : this.prediction == null ? List.of()
                : predictionLines(this.prediction);
        int size = pageSize();
        int pages = Math.max(1, (this.body.size() + size - 1) / size);
        if (this.page >= pages) {
            this.page = pages - 1;
        }
        if (this.prevButton != null) {
            this.prevButton.active = this.page > 0;
        }
        if (this.nextButton != null) {
            this.nextButton.active = this.page + 1 < pages;
        }
        if (this.enchantButton != null) {
            this.enchantButton.active = this.tab != Tab.ENCHANTING;
        }
        if (this.lootButton != null) {
            this.lootButton.active = this.tab != Tab.CONTAINER;
        }
        if (this.serverButton != null) {
            this.serverButton.active = this.tab != Tab.SERVER_DATA;
        }
        if (this.worldButton != null) {
            this.worldButton.active = this.tab != Tab.WORLD;
        }
    }

    private BlockPos targetPosition(Minecraft mc) {
        if (this.target != null) {
            return this.target;
        }
        return mc.hitResult instanceof BlockHitResult blockHit ? blockHit.getBlockPos() : null;
    }

    private Prediction containerPrediction(Minecraft mc) {
        BlockPos pos = targetPosition(mc);
        if (pos == null) {
            return Prediction.unavailable(I18n.s("toolkit.prediction.subject.container.none"),
                    DataScope.ABSENT,
                    List.of(I18n.s("toolkit.prediction.missing.container")));
        }
        return PredictionService.lootAt(mc, pos);
    }

    private int pageSize() {
        return Math.max(3, Math.min(12, (this.height - CONTENT_TOP - 130) / LINE_HEIGHT));
    }

    // -------------------------------------------------------- body composition

    /** The predicted loot/enchant rows, built here so every label is translatable. */
    private List<String> predictionLines(Prediction shown) {
        List<String> lines = new ArrayList<>();
        for (LootItem item : shown.items()) {
            lines.add(I18n.s("toolkit.prediction.slot.item", item.slot(), item.itemId(), item.count()));
        }
        for (EnchantOffer offer : shown.offers()) {
            if (offer.cost() <= 0) {
                lines.add(I18n.s("toolkit.prediction.slot.disabled", offer.slot() + 1));
                continue;
            }
            StringBuilder names = new StringBuilder();
            for (EnchantEntry entry : offer.entries()) {
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(entry.label());
            }
            String text = I18n.s("toolkit.prediction.slot.offer", offer.slot() + 1, offer.cost(),
                    names.length() == 0
                            ? I18n.s("toolkit.prediction.slot.empty.offer") : names.toString());
            if (!offer.clue().isEmpty()) {
                text += "  " + I18n.s("toolkit.prediction.slot.clue", offer.clue(),
                        I18n.s(EnchantOffer.MATCHED.equals(offer.clueState())
                                ? "toolkit.prediction.clue.matched"
                                : "toolkit.prediction.clue.mismatch"));
            }
            lines.add(text);
        }
        if (shown.exact() && lines.isEmpty()) {
            lines.add(I18n.s("toolkit.prediction.slot.empty.replay"));
        }
        return lines;
    }

    /** World rows, built from the model's structured fields (no English model text). */
    private List<String> worldLines(WorldPredict model) {
        List<String> lines = new ArrayList<>();
        if (model.seed().present()) {
            if (model.slime() != null) {
                lines.add(I18n.s("toolkit.world.slime", model.slime().chunkX(),
                        model.slime().chunkZ(), model.slime().blockX(), model.slime().blockZ(),
                        I18n.s(model.slime().slime()
                                ? "toolkit.world.slime.yes" : "toolkit.world.slime.no")));
            }
            for (WorldPredict.StructurePrediction structure : model.structures()) {
                lines.add(I18n.s("toolkit.world.structure", structure.structureId(),
                        structure.locatePos().getX(), structure.locatePos().getZ(),
                        String.format(java.util.Locale.ROOT, "%.1f", structure.distance()),
                        structure.direction()));
            }
            if (model.structures().isEmpty()) {
                lines.add(I18n.s("toolkit.world.structure.none", model.radiusBlocks()));
            }
        } else {
            lines.add(I18n.s("toolkit.world.seed.unavailable",
                    I18n.s(model.seed().scope().whyKey())));
            if (model.seed().scope() == DataScope.REMOTE_ONLY) {
                lines.add(I18n.s("toolkit.world.remote.1"));
                lines.add(I18n.s("toolkit.world.remote.2"));
                lines.add(I18n.s("toolkit.world.remote.3"));
            } else {
                for (String note : model.notes()) {
                    lines.add(note);
                }
            }
            lines.add(I18n.s("toolkit.world.structures.no.list"));
            lines.add(I18n.s("toolkit.world.slime.no.readout"));
        }
        if (model.seed().present()) {
            for (String note : model.notes()) {
                lines.add(note);
            }
        }
        return lines;
    }

    private List<String> worldHeaderLines(WorldPredict model) {
        List<String> out = new ArrayList<>();
        out.add(I18n.s("toolkit.world.header.seed", model.seed().describe(),
                I18n.s(model.seed().scope().key())));
        out.add(I18n.s("toolkit.world.header.cost", model.dimension(), model.radiusBlocks(),
                model.evaluatedCandidates(), model.truncated(), model.elapsedMillis()));
        if (model.seed().present()) {
            out.add(I18n.s("toolkit.world.header.source", model.seed().source()));
        } else {
            out.add(I18n.s("toolkit.world.header.reason",
                    I18n.s(model.seed().scope().whyKey())));
        }
        return out;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xE8101010);
        graphics.text(this.font, I18n.s("toolkit.prediction.header"), 10, 8,
                UiColors.NEUTRAL);
        graphics.text(this.font, I18n.s("toolkit.prediction.header.warn"), 10, 18,
                UiColors.MUTED);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);

        int y = CONTENT_TOP;
        if (this.world != null) {
            y = drawWorld(graphics, this.world, y);
        } else if (this.serverView != null) {
            y = drawServerData(graphics, this.serverView, y);
        } else if (this.prediction == null) {
            graphics.text(this.font, I18n.s("toolkit.prediction.none"), 10, y,
                    UiColors.NO_DATA);
        } else {
            y = drawPrediction(graphics, this.prediction, y);
        }

        int size = pageSize();
        int pages = Math.max(1, (this.body.size() + size - 1) / size);
        if (pages > 1) {
            graphics.text(this.font, I18n.s("toolkit.prediction.page", this.page + 1, pages), 185,
                    this.height - 31, UiColors.MUTED);
        }
        drawFooter(graphics);
    }

    private int drawPrediction(GuiGraphicsExtractor graphics, Prediction shown, int y) {
        int badgeColor = UiColors.prediction(shown.status());
        graphics.text(this.font, line(I18n.s("toolkit.prediction.line.badge",
                I18n.s(shown.badge().key()), shown.subject(),
                I18n.s(shown.status().key()))), 10, y, badgeColor);
        y += LINE_HEIGHT;
        if (shown.exact()) {
            graphics.text(this.font, line(I18n.s("toolkit.prediction.line.method", shown.method())),
                    10, y, UiColors.NEUTRAL);
            y += LINE_HEIGHT;
            graphics.text(this.font, line(I18n.s("toolkit.prediction.line.data",
                    I18n.s(shown.scope().key()), I18n.s(shown.scope().whyKey()))), 10, y,
                    UiColors.MUTED);
            y += LINE_HEIGHT;
            graphics.text(this.font, line(I18n.s("toolkit.prediction.line.seed",
                    I18n.s("toolkit.prediction.seed",
                            I18n.s(shown.seed().kindKey(), shown.seed().kind()),
                            shown.seed().valueText(), shown.seed().location()))), 10, y,
                    UiColors.MUTED);
            y += LINE_HEIGHT;
            if (!shown.verification().isEmpty()) {
                graphics.text(this.font, line(I18n.s("toolkit.prediction.line.verified",
                        shown.verification().get(0))), 10, y, UiColors.OK);
                y += LINE_HEIGHT;
            }
            if (this.tab == Tab.CONTAINER && shown.lootTableId() != null) {
                graphics.text(this.font, line(I18n.s("toolkit.prediction.line.loottable",
                        shown.lootTableId())), 10, y, UiColors.MUTED);
                y += LINE_HEIGHT;
            }
        } else {
            graphics.text(this.font, line(I18n.s("toolkit.prediction.line.why",
                    I18n.s(shown.scope().key()), I18n.s(shown.scope().whyKey()))),
                    10, y, UiColors.NO_DATA);
            y += LINE_HEIGHT;
            graphics.text(this.font, I18n.s("toolkit.prediction.line.missing"), 10, y,
                    UiColors.NO_DATA);
            y += LINE_HEIGHT;
            for (String missing : shown.missing()) {
                graphics.text(this.font, line(" - " + missing), 14, y, UiColors.NO_DATA);
                y += LINE_HEIGHT;
            }
        }
        y += 6;
        if (shown.exact()) {
            graphics.text(this.font, I18n.s("toolkit.prediction.predicted"), 10, y,
                    UiColors.HEADING);
            y += LINE_HEIGHT;
            y = drawBody(graphics, this.body, y);
        }
        return y;
    }

    private int drawWorld(GuiGraphicsExtractor graphics, WorldPredict snapshot, int y) {
        int color = UiColors.badge(snapshot.badge());
        graphics.text(this.font, line(I18n.s("toolkit.world.line",
                I18n.s(snapshot.badge().key()))), 10, y, color);
        y += LINE_HEIGHT;
        for (String header : worldHeaderLines(snapshot)) {
            graphics.text(this.font, line(header), 10, y, UiColors.NEUTRAL);
            y += LINE_HEIGHT;
        }
        y += 3;
        graphics.text(this.font, I18n.s("toolkit.world.rows.legend"), 10, y,
                UiColors.HEADING);
        y += LINE_HEIGHT;
        return drawBody(graphics, this.body, y);
    }

    private int drawServerData(GuiGraphicsExtractor graphics, ServerDataView.View view, int y) {
        int color = UiColors.presence(view.hasTag());
        graphics.text(this.font, line(I18n.s(view.hasTag()
                ? "toolkit.serverdata.line.sent" : "toolkit.serverdata.line.nodata", view.subject())),
                10, y, color);
        y += LINE_HEIGHT;
        graphics.text(this.font, line(I18n.s("toolkit.prediction.line.scope",
                I18n.s(view.scope().key()), I18n.s(view.scope().whyKey()))), 10, y,
                UiColors.MUTED);
        y += LINE_HEIGHT + 4;
        graphics.text(this.font, I18n.s("toolkit.serverdata.heading"), 10, y,
                UiColors.HEADING);
        y += LINE_HEIGHT;
        return drawBody(graphics, this.body, y);
    }

    private int drawBody(GuiGraphicsExtractor graphics, List<String> lines, int y) {
        int size = pageSize();
        int start = this.page * size;
        int end = Math.min(lines.size(), start + size);
        for (int i = start; i < end; i++) {
            String text = lines.get(i);
            boolean heading = text.startsWith(HEADING);
            if (heading) {
                text = text.substring(HEADING.length());
            }
            graphics.text(this.font, line(text), 14, y,
                    heading ? UiColors.HEADING : UiColors.NEUTRAL);
            y += LINE_HEIGHT;
        }
        return y;
    }

    private void drawFooter(GuiGraphicsExtractor graphics) {
        graphics.text(this.font, I18n.s("toolkit.prediction.footer.1"),
                10, this.height - 62, UiColors.MUTED);
        graphics.text(this.font, I18n.s("toolkit.prediction.footer.2"),
                10, this.height - 51, UiColors.MUTED);
        graphics.text(this.font, line(I18n.s("toolkit.prediction.footer.3")),
                10, this.height - 13, UiColors.MUTED);
    }

    /** Fits a single line to the screen; the full text is in the evidence JSON. */
    private String line(String text) {
        if (text == null) {
            return "";
        }
        int max = Math.max(20, this.width - 20);
        if (this.font.width(text) <= max) {
            return text;
        }
        for (int end = text.length(); end > 0; end--) {
            String candidate = text.substring(0, end) + "...";
            if (this.font.width(candidate) <= max) {
                return candidate;
            }
        }
        return "...";
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(null);
    }
}
