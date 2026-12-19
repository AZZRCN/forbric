package dev.toolkit.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.toolkit.core.ClassIndex;
import dev.toolkit.core.provenance.FieldReferences;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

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
 * In-game evidence driver for the UI layout pass.
 *
 * <p>It joins the demo world, sets the GUI scale explicitly (2 and 3), opens the
 * existing {@link ToolkitScreen} on each measured tab, and saves a framebuffer
 * screenshot per view under {@code screenshots/}. At the same time it records the
 * screen's own measured layout report ({@code ToolkitScreen.layoutReport()}), so
 * "the row fits at this scale" is a number from the widgets, not a claim.
 *
 * <p>It never fabricates a screenshot: a file is only reported after it exists
 * on disk.
 */
public final class UiProof {

    private static final String ENABLED = "toolkit.ui.proof";
    private static final String SCALES = "toolkit.ui.scales";
    private static final String AUTHOR_FIELD_CLASS = "net.minecraft.world.entity.Entity";
    private static final String AUTHOR_FIELD = "noPhysics";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<String> LOG = new ArrayList<>();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    private static final List<View> VIEWS = new ArrayList<>();

    private record View(int scale, String view, String name) {}

    private static List<View> views() {
        if (VIEWS.isEmpty()) {
            for (int scale : requestedScales()) {
                VIEWS.add(new View(scale, "tree",
                        "ui-scale" + scale + "-01-tab-row.png"));
                VIEWS.add(new View(scale, "automation",
                        "ui-scale" + scale + "-02-automation.png"));
                VIEWS.add(new View(scale, "author",
                        "ui-scale" + scale + "-03-author.png"));
                VIEWS.add(new View(scale, "snapshot",
                        "ui-scale" + scale + "-04-snapshot.png"));
            }
        }
        return VIEWS;
    }

    private static boolean started;
    private static boolean finished;
    private static int ticks;
    private static int index;
    private static int waitUntil;
    private static int substep;
    private static int currentScale = -1;
    private static ToolkitScreen screen;
    private static String currentReport = "";

    private UiProof() {}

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
            System.out.println("[ToolkitUiProof] joined world; preparing " + views().size()
                    + " screenshots");
            LOG.add("joined world at tick=" + ticks);
            REPORT.put("scales", requestedScales());
        }
        // The Author tab shows real readers only after the reference index is
        // built; wait for it instead of screenshotting "waiting for index".
        if (!Boolean.TRUE.equals(REPORT.get("indexGate"))) {
            if (ProvenanceService.index() == null && ticks < 1200) {
                if (ticks % 100 == 0) {
                    LOG.add("WAIT index: " + ProvenanceService.status());
                }
                return;
            }
            REPORT.put("indexGate", true);
            REPORT.put("indexStatus", ProvenanceService.status());
            LOG.add("INDEX " + ProvenanceService.status());
        }
        if (index >= views().size()) {
            if (ticks >= waitUntil) {
                finish(mc);
            }
            return;
        }
        if (waitUntil != 0 && ticks < waitUntil) {
            return;
        }
        View view = views().get(index);
        switch (substep) {
            case 0 -> {
                if (view.scale != currentScale) {
                    currentScale = view.scale;
                    mc.options.guiScale().set(view.scale);
                    mc.resizeGui();
                    LOG.add("SCALE set=" + view.scale + " logical="
                            + mc.getWindow().getGuiScaledWidth() + "x"
                            + mc.getWindow().getGuiScaledHeight());
                    waitUntil = ticks + 8;
                }
                substep = 1;
            }
            case 1 -> {
                if (screen == null || mc.gui.screen() != screen) {
                    screen = new ToolkitScreen();
                    mc.gui.setScreen(screen);
                    waitUntil = ticks + 3;
                    substep = 2;
                    return;
                }
                substep = 2;
            }
            case 2 -> {
                showView(mc, screen, view.view);
                currentReport = screen.layoutReport();
                LOG.add("VIEW " + view.view + " scale=" + view.scale + " " + currentReport);
                System.out.println("[ToolkitUiProof] VIEW " + view.view + " scale=" + view.scale
                        + " " + currentReport);
                waitUntil = ticks + 18;
                substep = 3;
            }
            case 3 -> {
                REPORT.put("layout_" + view.name(), currentReport);
                boolean grabbed = grab(mc, view);
                REPORT.put("grabbed_" + view.name(), grabbed);
                LOG.add("GRAB scale=" + view.scale + " view=" + view.view + " file="
                        + view.name() + " ok=" + grabbed);
                waitUntil = ticks + 10;
                substep = 4;
            }
            default -> {
                index++;
                substep = 0;
                waitUntil = 0;
            }
        }
    }

    private static List<Integer> requestedScales() {
        List<Integer> out = new ArrayList<>();
        String raw = System.getProperty(SCALES, "2,3");
        for (String piece : raw.split(",")) {
            try {
                out.add(Integer.parseInt(piece.trim()));
            } catch (RuntimeException ignored) {
                // a malformed extra scale is skipped, not silently changed
            }
        }
        return out;
    }

    private static void showView(Minecraft mc, ToolkitScreen target, String view) {
        // The author mode is global; force it off for everything except the
        // Author frame so the side panel cannot cover another tab's content.
        if (!"author".equals(view)) {
            target.setAuthorModeForEvidence(false);
        }
        switch (view) {
            case "tree" -> target.showForEvidence("tree", false);
            case "automation" -> target.showForEvidence("automation", false);
            case "snapshot" -> {
                String id = null;
                List<SnapshotService.Entry> entries = SnapshotService.list(mc);
                if (!entries.isEmpty() && entries.get(0).snapshot() != null) {
                    id = entries.get(0).snapshot().id;
                }
                target.showSnapshotForEvidence(id);
            }
            case "author" -> {
                RootRef root = evidenceRoot(mc);
                boolean selected = false;
                ClassIndex index = IndexService.index();
                FieldReferences.Index refs = ProvenanceService.index();
                if (root != null && index != null) {
                    ClassIndex.FieldHit hit = null;
                    for (ClassIndex.FieldHit candidate : index.byClassNameExact(AUTHOR_FIELD_CLASS, 4000)) {
                        if (candidate.fieldName().equals(AUTHOR_FIELD)) {
                            hit = candidate;
                            break;
                        }
                    }
                    if (hit != null) {
                        target.showAuthorFieldForEvidence(root, AUTHOR_FIELD_CLASS, AUTHOR_FIELD);
                        selected = true;
                        REPORT.put("authorField", hit.display());
                    }
                }
                REPORT.put("authorIndexReady", refs != null);
                REPORT.put("authorFieldSelected", selected);
                if (!selected) {
                    target.showAuthorForEvidence("author");
                }
                LOG.add("AUTHOR fieldSelected=" + selected + " indexReady=" + (refs != null));
            }
            default -> target.showForEvidence("tree", false);
        }
    }

    private static RootRef evidenceRoot(Minecraft mc) {
        try {
            var players = mc.getSingleplayerServer().getPlayerList().getPlayers();
            if (players.isEmpty()) {
                return null;
            }
            var player = players.get(0);
            return new RootRef("player", player.getUUID().toString(), player,
                    "Player (" + player.getScoreboardName() + ", server, ui evidence)", true);
        } catch (RuntimeException failure) {
            LOG.add("root failed: " + failure);
            return null;
        }
    }

    private static boolean grab(Minecraft mc, View view) {
        try {
            Files.createDirectories(mc.gameDirectory.toPath().resolve("screenshots"));
            Screenshot.grab(mc.gameDirectory, view.name,
                    mc.gameRenderer.mainRenderTarget(), 1, message -> {});
            return true;
        } catch (RuntimeException | IOException failure) {
            LOG.add("grab failed " + view.name + ": " + failure);
            System.out.println("[ToolkitUiProof] GRAB-FAIL " + view.name + " " + failure);
            return false;
        }
    }

    private static void finish(Minecraft mc) {
        finished = true;
        REPORT.put("log", LOG);
        REPORT.put("screenWidth", mc.getWindow().getGuiScaledWidth());
        REPORT.put("screenHeight", mc.getWindow().getGuiScaledHeight());
        REPORT.put("guiScale", mc.options.guiScale().get());
        Path directory = mc.gameDirectory.toPath().resolve("screenshots");
        List<String> files = new ArrayList<>();
        for (View view : views()) {
            Path file = directory.resolve(view.name());
            if (Files.isRegularFile(file)) {
                try {
                    files.add(view.name() + " bytes=" + Files.size(file));
                } catch (IOException ignored) {
                    files.add(view.name() + " (unreadable)");
                }
            }
        }
        REPORT.put("screenshotFiles", files);
        write(mc);
        System.out.println("[ToolkitUiProof] DONE screenshots=" + files.size() + " " + files);
    }

    private static void write(Minecraft mc) {
        try {
            Path path = mc.gameDirectory.toPath().resolve("toolkit").resolve("ui-proof.json");
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(REPORT, writer);
            }
            System.out.println("[ToolkitUiProof] REPORT " + path.toAbsolutePath());
        } catch (IOException failure) {
            System.out.println("[ToolkitUiProof] report write failed: " + failure);
        }
    }
}
