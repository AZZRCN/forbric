package dev.toolkit.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.toolkit.client.rules.RulesClient;
import dev.toolkit.client.rules.RulesScreen;
import dev.toolkit.core.snapshot.Snapshot;
import dev.toolkit.core.snapshot.SnapshotRegion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-game evidence driver for the localisation round.
 *
 * <p>It never switches the language itself: the client is started from a fresh
 * game directory whose {@code options.txt} contains {@code lang:zh_cn} (or
 * {@code en_us} for the control run), so the screenshots show the real startup
 * language path, not a runtime hack. The driver records the language the client
 * reports and the resolved text of a known key, so a screenshot cannot be
 * mislabelled.
 *
 * <p>Views: the measured tab row, the rules screen with a rule selected (badge
 * legend + remote note), the Automation tab, the Prediction screen in its
 * {@code NO DATA} state, and the Snapshot tab with the real restore confirmation
 * text. A second GUI scale captures the tab row and Automation at scale 3.
 */
public final class I18nProof {

    private static final String ENABLED = "toolkit.i18n.proof";
    private static final String LANG = "toolkit.i18n.lang";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<String> LOG = new ArrayList<>();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();
    private static final List<Step> STEPS = new ArrayList<>();

    private record Step(int scale, String view, String file) {}

    private static boolean started;
    private static boolean finished;
    private static int ticks;
    private static int index;
    private static int waitUntil;
    private static int substep;
    private static int currentScale = -1;
    private static String currentReport = "";
    private static Object screen;
    private static volatile String snapshotId;
    private static boolean snapshotRequested;
    private static boolean restorePrepared;

    private I18nProof() {}

    private static String lang() {
        return System.getProperty(LANG, "zh_cn");
    }

    private static List<Step> steps() {
        if (STEPS.isEmpty()) {
            String prefix = lang() + "-";
            STEPS.add(new Step(2, "tabrow", prefix + "01-tab-row.png"));
            STEPS.add(new Step(2, "rules", prefix + "02-rules-legend.png"));
            STEPS.add(new Step(2, "automation", prefix + "03-automation.png"));
            STEPS.add(new Step(2, "prediction", prefix + "04-prediction-nodata.png"));
            STEPS.add(new Step(2, "snapshot", prefix + "05-snapshot-confirm.png"));
            STEPS.add(new Step(3, "tabrow", prefix + "06-tab-row-scale3.png"));
            STEPS.add(new Step(3, "automation", prefix + "07-automation-scale3.png"));
            if (!"zh_cn".equals(lang())) {
                // The English control run only needs to show nothing regressed.
                STEPS.clear();
                STEPS.add(new Step(2, "tabrow", prefix + "01-tab-row.png"));
                STEPS.add(new Step(2, "automation", prefix + "02-automation.png"));
                STEPS.add(new Step(2, "rules", prefix + "03-rules-legend.png"));
            }
        }
        return STEPS;
    }

    public static void tick(Minecraft mc) {
        if (!Boolean.getBoolean(ENABLED) || finished) {
            return;
        }
        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) {
            return;
        }
        ticks++;
        if (ticks < 60) {
            return;
        }
        if (!started) {
            started = true;
            REPORT.put("requestedLanguage", lang());
            REPORT.put("selectedLanguage", mc.getLanguageManager().getSelected());
            REPORT.put("resolvedTreeTab", dev.toolkit.client.I18n.s("toolkit.tab.tree"));
            REPORT.put("resolvedLegend", dev.toolkit.client.I18n.s("toolkit.rules.legend.1"));
            REPORT.put("resolvedConfirm", dev.toolkit.client.I18n.s(
                    "toolkit.snapshot.confirm.summary", "id", "manual", 0, 0, 0, 0, 0, 0, 0, 0));
            LOG.add("language selected=" + mc.getLanguageManager().getSelected()
                    + " requested=" + lang());
            System.out.println("[ToolkitI18nProof] language selected="
                    + mc.getLanguageManager().getSelected() + " requested=" + lang());
            if (!lang().equals(mc.getLanguageManager().getSelected())) {
                LOG.add("LANGUAGE-MISMATCH the client did not start in the requested language");
            }
        }
        if (index >= steps().size()) {
            if (ticks >= waitUntil) {
                finish(mc);
            }
            return;
        }
        if (waitUntil != 0 && ticks < waitUntil) {
            return;
        }
        Step step = steps().get(index);
        switch (substep) {
            case 0 -> {
                if (step.scale != currentScale) {
                    currentScale = step.scale;
                    mc.options.guiScale().set(step.scale);
                    mc.resizeGui();
                    LOG.add("SCALE set=" + step.scale + " logical="
                            + mc.getWindow().getGuiScaledWidth() + "x"
                            + mc.getWindow().getGuiScaledHeight());
                    waitUntil = ticks + 8;
                }
                substep = 1;
            }
            case 1 -> {
                if ("snapshot".equals(step.view) && snapshotId == null) {
                    requestSnapshot(mc);
                    waitUntil = ticks + 40;
                    return;
                }
                screen = createScreen(mc, step.view);
                currentReport = reportFor(step.view);
                LOG.add("VIEW " + step.view + " scale=" + step.scale + " " + currentReport);
                System.out.println("[ToolkitI18nProof] VIEW " + step.view + " scale="
                        + step.scale + " " + currentReport);
                waitUntil = ticks + 6;
                substep = 2;
            }
            case 2 -> {
                if ("snapshot".equals(step.view) && !restorePrepared) {
                    restorePrepared = true;
                    ((ToolkitScreen) screen).prepareSnapshotRestoreForEvidence();
                    LOG.add("SNAPSHOT restore confirmation requested");
                    waitUntil = ticks + 20;
                    return;
                }
                waitUntil = ticks + 18;
                substep = 3;
            }
            case 3 -> {
                REPORT.put("layout_" + step.file, currentReport);
                boolean grabbed = grab(mc, step.file);
                REPORT.put("grabbed_" + step.file, grabbed);
                LOG.add("GRAB " + step.file + " ok=" + grabbed);
                waitUntil = ticks + 8;
                substep = 4;
            }
            default -> {
                index++;
                substep = 0;
                waitUntil = 0;
                screen = null;
            }
        }
    }

    private static Object createScreen(Minecraft mc, String view) {
        switch (view) {
            case "rules" -> {
                RulesScreen rules = new RulesScreen(RulesClient.engine(mc));
                mc.gui.setScreen(rules);
                rules.selectForEvidence("long-reach");
                return rules;
            }
            case "prediction" -> {
                // An above-world block position guarantees the honest NO DATA state.
                PredictionScreen prediction = new PredictionScreen(
                        PredictionScreen.Tab.SERVER_DATA, new BlockPos(0, 400, 0));
                mc.gui.setScreen(prediction);
                return prediction;
            }
            case "snapshot" -> {
                ToolkitScreen editor = new ToolkitScreen();
                mc.gui.setScreen(editor);
                editor.showSnapshotForEvidence(snapshotId);
                return editor;
            }
            case "automation" -> {
                ToolkitScreen editor = new ToolkitScreen();
                mc.gui.setScreen(editor);
                editor.showForEvidence("automation", false);
                return editor;
            }
            default -> {
                ToolkitScreen editor = new ToolkitScreen();
                mc.gui.setScreen(editor);
                editor.showForEvidence("tree", false);
                return editor;
            }
        }
    }

    private static String reportFor(String view) {
        if (screen instanceof ToolkitScreen editor) {
            return editor.layoutReport();
        }
        if (screen instanceof RulesScreen rules) {
            return "rules{width=" + rules.width + ", height=" + rules.height + "}";
        }
        if (screen instanceof PredictionScreen prediction) {
            return "prediction{width=" + prediction.width + ", height=" + prediction.height + "}";
        }
        if (screen instanceof net.minecraft.client.gui.screens.Screen any) {
            return "screen{width=" + any.width + ", height=" + any.height + "}";
        }
        return "";
    }

    private static void requestSnapshot(Minecraft mc) {
        snapshotRequested = true;
        var player = mc.player;
        int minY = mc.level.getMinY();
        int maxY = mc.level.getMaxY();
        mc.getSingleplayerServer().execute(() -> {
            try {
                SnapshotRegion region = SnapshotRegion.around(player.blockPosition().getX(),
                        player.blockPosition().getY(), player.blockPosition().getZ(), 1, 32,
                        minY, maxY);
                Snapshot snapshot = SnapshotService.capture(mc, region,
                        SnapshotService.KIND_MANUAL,
                        dev.toolkit.client.I18n.s("toolkit.snapshot.note.ui"));
                SnapshotService.write(mc, snapshot);
                snapshotId = snapshot.id;
                LOG.add("snapshot captured id=" + snapshot.id + " region=" + region.describe());
                System.out.println("[ToolkitI18nProof] snapshot id=" + snapshot.id);
            } catch (Throwable failure) {
                LOG.add("snapshot capture failed: " + failure);
                System.out.println("[ToolkitI18nProof] snapshot capture failed " + failure);
            }
        });
    }

    private static boolean grab(Minecraft mc, String name) {
        try {
            Files.createDirectories(mc.gameDirectory.toPath().resolve("screenshots"));
            Screenshot.grab(mc.gameDirectory, name,
                    mc.gameRenderer.mainRenderTarget(), 1, message -> {});
            return true;
        } catch (RuntimeException | IOException failure) {
            LOG.add("grab failed " + name + ": " + failure);
            System.out.println("[ToolkitI18nProof] GRAB-FAIL " + name + " " + failure);
            return false;
        }
    }

    private static void finish(Minecraft mc) {
        finished = true;
        REPORT.put("log", LOG);
        REPORT.put("selectedLanguage", mc.getLanguageManager().getSelected());
        REPORT.put("screenWidth", mc.getWindow().getGuiScaledWidth());
        REPORT.put("screenHeight", mc.getWindow().getGuiScaledHeight());
        REPORT.put("guiScale", mc.options.guiScale().get());
        Path directory = mc.gameDirectory.toPath().resolve("screenshots");
        List<String> files = new ArrayList<>();
        for (Step step : steps()) {
            Path file = directory.resolve(step.file);
            if (Files.isRegularFile(file)) {
                try {
                    files.add(step.file + " bytes=" + Files.size(file));
                } catch (IOException ignored) {
                    files.add(step.file + " (unreadable)");
                }
            }
        }
        REPORT.put("screenshotFiles", files);
        write(mc);
        System.out.println("[ToolkitI18nProof] DONE screenshots=" + files.size() + " " + files);
    }

    private static void write(Minecraft mc) {
        try {
            Path path = mc.gameDirectory.toPath().resolve("toolkit").resolve("i18n-proof.json");
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(REPORT, writer);
            }
            System.out.println("[ToolkitI18nProof] REPORT " + path.toAbsolutePath());
        } catch (IOException failure) {
            System.out.println("[ToolkitI18nProof] report write failed: " + failure);
        }
    }
}
