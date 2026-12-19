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
 * In-game evidence driver for author mode.
 *
 * <p>It waits for the startup field/reference indexes, opens the existing
 * {@link ToolkitScreen} on the Author tab with a real field selected
 * ({@code BlockBehaviour$BlockStateBase#destroySpeed}, a field with real game
 * readers), takes an in-game framebuffer screenshot, and writes the measured
 * numbers plus the panel's exact text to {@code toolkit/author-proof.json}.
 *
 * <p>It never invents a reader count: the JSON copies the index's own
 * {@code [ToolkitRefs]} numbers and the field's {@link FieldReferences.FieldReading}.
 */
public final class AuthorProof {

    private static final String ENABLED = "toolkit.author.proof";
    private static final String EVIDENCE_CLASS_NAME = "net.minecraft.world.entity.Entity";
    private static final String EVIDENCE_FIELD = "noPhysics";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<String> LOG = new ArrayList<>();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    private static boolean started;
    private static boolean screenshotRequested;
    private static boolean finished;
    private static int ticks;
    private static int openedAt;
    private static int screenshotAt;
    private static ToolkitScreen screen;

    private AuthorProof() {}

    public static void tick(Minecraft mc) {
        if (!Boolean.getBoolean(ENABLED) || finished) {
            return;
        }
        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) {
            return;
        }
        ticks++;
        if (ticks < 100) {
            return;
        }

        FieldReferences.Index refs = ProvenanceService.index();
        if (refs == null) {
            if (ticks % 100 == 0) {
                log("WAIT reference index: " + ProvenanceService.status());
            }
            if (ticks > 2400) {
                log("FAIL reference index did not finish within 2400 ticks");
                writeReport(mc);
                finished = true;
            }
            return;
        }

        if (!started) {
            started = true;
            log("INDEX " + ProvenanceService.status());
            log("INDEX refs=" + refs.refCount()
                    + " classes=" + refs.classCount()
                    + " scanned=" + refs.classesScanned()
                    + " fieldsWithRefs=" + refs.fieldsWithReaders()
                    + " methods=" + refs.readerMethods()
                    + " complete=" + refs.complete()
                    + " millis=" + refs.millis()
                    + " budgetMs=" + refs.budgetMillis());
            ClassIndex index = IndexService.index();
            if (index == null) {
                log("FAIL field index missing while reference index exists");
                writeReport(mc);
                finished = true;
                return;
            }
            ClassIndex.FieldHit hit = null;
            for (ClassIndex.FieldHit candidate : index.byClassNameExact(EVIDENCE_CLASS_NAME, 4000)) {
                if (candidate.fieldName().equals(EVIDENCE_FIELD)) {
                    hit = candidate;
                    break;
                }
            }
            if (hit == null) {
                log("FAIL field not found: " + EVIDENCE_CLASS_NAME + "#" + EVIDENCE_FIELD);
                writeReport(mc);
                finished = true;
                return;
            }
            FieldReferences.FieldReading reading = refs.lookup(hit.className(), hit.fieldName(),
                    hit.typeName());
            log("FIELD " + hit.display());
            log("READERS sites=" + reading.readerSites()
                    + " methods=" + reading.distinctReaderMethods()
                    + " classes=" + reading.readerClasses()
                    + " writers=" + reading.writerSites()
                    + " rawSites=" + reading.rawReaderSites()
                    + " complete=" + reading.complete()
                    + " note=" + reading.note());
            List<String> top = new ArrayList<>();
            for (FieldReferences.Ref ref : reading.readers()) {
                log("READER " + ref.label());
                if (top.size() < 12) {
                    top.add(ref.label());
                }
            }
            REPORT.put("field", hit.display());
            REPORT.put("className", hit.className());
            REPORT.put("fieldName", hit.fieldName());
            REPORT.put("typeName", hit.typeName());
            REPORT.put("readerSites", reading.readerSites());
            REPORT.put("readerMethods", reading.distinctReaderMethods());
            REPORT.put("readerClasses", reading.readerClasses());
            REPORT.put("writerSites", reading.writerSites());
            REPORT.put("readersComplete", reading.complete());
            REPORT.put("note", reading.note());
            REPORT.put("topReaders", top);
            REPORT.put("indexMillis", refs.millis());
            REPORT.put("indexBudgetMillis", refs.budgetMillis());
            REPORT.put("indexRefs", refs.refCount());
            REPORT.put("indexClasses", refs.classCount());
            REPORT.put("indexScanned", refs.classesScanned());
            REPORT.put("indexMethods", refs.readerMethods());
            REPORT.put("indexComplete", refs.complete());
            REPORT.put("indexStatus", ProvenanceService.status());
            List<Map<String, Object>> candidates = new ArrayList<>();
            for (String[] candidate : new String[][]{
                    {"net.minecraft.world.level.Level", "isClientSide", "boolean"},
                    {"net.minecraft.world.entity.Entity", "noPhysics", "boolean"},
                    {"net.minecraft.client.Minecraft", "player",
                            "net.minecraft.client.player.LocalPlayer"},
                    {"net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase",
                            "destroySpeed", "float"}}) {
                FieldReferences.FieldReading other = refs.lookup(candidate[0], candidate[1],
                        candidate[2]);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("field", candidate[0] + "#" + candidate[1]);
                row.put("readerSites", other.readerSites());
                row.put("readerMethods", other.distinctReaderMethods());
                row.put("readerClasses", other.readerClasses());
                candidates.add(row);
                log("CANDIDATE " + candidate[0] + "#" + candidate[1] + " readers="
                        + other.readerSites() + " methods=" + other.distinctReaderMethods()
                        + " classes=" + other.readerClasses());
            }
            REPORT.put("candidates", candidates);

            var players = mc.getSingleplayerServer().getPlayerList().getPlayers();
            if (players.isEmpty()) {
                log("FAIL no integrated-server player to use as the save-side root");
                writeReport(mc);
                finished = true;
                return;
            }
            var player = players.get(0);
            var evidenceRoot = new RootRef("player", player.getUUID().toString(), player,
                    "Player (" + player.getScoreboardName() + ", server, author evidence)", true);
            screen = new ToolkitScreen();
            mc.gui.setScreen(screen);
            screen.showAuthorFieldForEvidence(evidenceRoot, EVIDENCE_CLASS_NAME, EVIDENCE_FIELD);
            openedAt = ticks;
            log("SCREEN opened Author tab field=" + EVIDENCE_CLASS_NAME + "#" + EVIDENCE_FIELD);
            return;
        }

        if (!screenshotRequested && ticks >= openedAt + 30) {
            screenshotRequested = true;
            screenshotAt = ticks;
            Screenshot.grab(mc, false);
            log("SCREENSHOT grab requested (screenshots/ in the game dir)");
            return;
        }
        if (screenshotRequested && ticks >= screenshotAt + 20) {
            REPORT.put("panelLines", screen == null ? List.of() : screen.authorPanelLinesForEvidence());
            REPORT.put("log", LOG);
            findScreenshot(mc);
            writeReport(mc);
            finished = true;
        }
    }

    private static void findScreenshot(Minecraft mc) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("screenshots");
            if (!Files.isDirectory(directory)) {
                return;
            }
            Path newest = null;
            long newestMillis = Long.MIN_VALUE;
            try (var stream = Files.list(directory)) {
                for (Path path : stream.toList()) {
                    if (!path.getFileName().toString().endsWith(".png")) {
                        continue;
                    }
                    long modified = Files.getLastModifiedTime(path).toMillis();
                    if (modified > newestMillis) {
                        newestMillis = modified;
                        newest = path;
                    }
                }
            }
            if (newest != null) {
                REPORT.put("screenshot", newest.toAbsolutePath().toString());
                log("SCREENSHOT file=" + newest.getFileName());
            }
        } catch (IOException failure) {
            log("SCREENSHOT scan failed: " + failure);
        }
    }

    private static void writeReport(Minecraft mc) {
        try {
            Path path = mc.gameDirectory.toPath().resolve("toolkit").resolve("author-proof.json");
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(REPORT, writer);
            }
            log("REPORT " + path.toAbsolutePath());
        } catch (IOException failure) {
            System.out.println("[ToolkitAuthorProof] write failed: " + failure);
        }
    }

    private static void log(String message) {
        LOG.add(message);
        System.out.println("[ToolkitAuthorProof] " + message);
    }
}
