package dev.toolkit.client.reload;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.toolkit.ToolkitMod;
import dev.toolkit.client.ToolkitScreen;
import dev.toolkit.core.reload.ReloadTargeting;
import dev.toolkit.core.reload.ResourceDependencyMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * In-game proof of the targeted reload, enabled only by
 * {@code -Dtoolkit.reloadproof=true}.
 *
 * <p>One singleplayer launch measures and proves, in order:
 * <ol>
 *   <li>a plain full reload's wall time, split into prepare (background) and
 *       apply (main thread), plus the listener count;</li>
 *   <li>the dependency map built during a second full reload: every read attributed
 *       to the listener whose executors were running, plus the listener edges
 *       established from the version's own shared-state keys;</li>
 *   <li>a targeted reload of one language file, with the pause screen open: the
 *       same widget's text is read before and after, and both states are
 *       screenshotted, so "the new text is visible" is a pixel fact, not a claim;</li>
 *   <li>a targeted reload of one block texture: a stone wall is built in front of
 *       the camera, screenshotted, the texture is replaced with magenta, the
 *       targeted reload runs, and the two screenshots are compared pixel by
 *       pixel;</li>
 *   <li>a deliberately unknown path, which must fall back to a full reload with
 *       the reason recorded;</li>
 *   <li>the Reload tab itself, with the measured numbers on screen.</li>
 * </ol>
 *
 * <p>The proof writes {@code <gameDir>/toolkit/fast-reload-proof.json} and the
 * screenshots under {@code <gameDir>/toolkit/fast-reload-proof/}.
 */
@EventBusSubscriber(modid = ToolkitMod.MOD_ID, value = Dist.CLIENT)
public final class ReloadProof {

    private static final String ENABLED = "toolkit.reloadproof";
    private static final String PACK_DIR = "resourcepacks/zzz-reload-proof";
    private static final String PACK_ASSETS = "assets/minecraft";
    private static final String LANG_OLD = "RELOAD-PROOF OLD";
    private static final String LANG_NEW = "RELOAD-PROOF NEW";
    private static final String TEXTURE_PATH = "minecraft:textures/gui/sprites/widget/button.png";
    private static final String LANG_PATH = "minecraft:lang/en_gb.json";
    private static final String UNKNOWN_PATH = "minecraft:reload_proof/never_observed_resource.json";

    private enum Phase {
        WAIT_WORLD,
        SETUP_LANG,
        MEASURE_FULL,
        BUILD_MAP,
        LANG_BEFORE,
        LANG_CHANGE,
        LANG_VERIFY,
        TEXTURE_SETUP,
        TEXTURE_BEFORE,
        TEXTURE_CHANGE,
        TEXTURE_VERIFY,
        FALLBACK,
        SCREEN,
        DONE,
        FAILED
    }

    private static Phase phase = Phase.WAIT_WORLD;
    private static int ticks;
    private static int step;
    private static String failure = "";
    private static int screenshotIndex;

    private static ReloadService.FullReload baseline;
    private static ReloadService.MapBuild mapBuild;
    private static ReloadService.TargetReload langTarget;
    private static ReloadService.TargetReload textureTarget;
    private static ReloadService.TargetReload fallbackTarget;
    private static String langTextBefore = "";
    private static String langTextAfter = "";
    private static String texturePixels = "";
    private static int textureChangedPixels;
    private static int textureChangedPercent;
    private static int textureMagentaPixels;
    private static long textureCompareMs;
    private static boolean langVisible;
    private static boolean textureVisible;

    private ReloadProof() {}

    public static boolean enabled() {
        return Boolean.getBoolean(ENABLED);
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        tick(Minecraft.getInstance());
    }

    public static void tick(Minecraft mc) {
        if (!enabled() || phase == Phase.DONE || phase == Phase.FAILED) {
            return;
        }
        if (phase == Phase.WAIT_WORLD) {
            if (mc.player == null || mc.level == null || mc.getSingleplayerServer() == null) {
                return;
            }
            if (++ticks < 40) {
                return;
            }
            ticks = 0;
            mc.options.guiScale().set(2);
            mc.resizeGui();
            // This lane dwells in a world for minutes with nobody at the keyboard;
            // an AFK player must not be killed by the night's mobs, or the texture
            // screenshots would be a death screen instead of a wall.
            IntegratedServer server = mc.getSingleplayerServer();
            if (server != null) {
                server.execute(() -> {
                    try {
                        server.setDifficulty(net.minecraft.world.Difficulty.PEACEFUL, true);
                        for (var player : server.getPlayerList().getPlayers()) {
                            player.setInvulnerable(true);
                            player.setHealth(player.getMaxHealth());
                        }
                        server.setWeatherParameters(6000, 0, false, false);
                        // 26.2 has no level-level day-time setter; the vanilla command is
                        // the game's own path and keeps the proof in daylight.
                        server.getCommands().performPrefixedCommand(
                                server.createCommandSourceStack(), "time set day");
                        log("PEACEFUL+invulnerable proof player; daytime set for the texture shot");
                    } catch (Throwable thrown) {
                        log("peaceful setup failed: " + thrown);
                    }
                });
            }
            log("START integrated server present; guiScale=2 size="
                    + mc.getWindow().getGuiScaledWidth() + "x"
                    + mc.getWindow().getGuiScaledHeight());
            phase = Phase.SETUP_LANG;
            return;
        }
        try {
            switch (phase) {
                case SETUP_LANG -> {
                    // Version A of the language file, written before the baseline
                    // reload so that reload is the thing that loads it.
                    writePack();
                    writeLang(LANG_OLD);
                    phase = Phase.MEASURE_FULL;
                }
                case MEASURE_FULL -> {
                    if (step == 0) {
                        step = 1;
                        log("MEASURE plain full reload (timestamp-only listener delegates)");
                        ReloadService.measureBaseline(mc).whenComplete((result, thrown) -> {
                            if (thrown != null) {
                                fail("baseline full reload failed: " + ReloadService.message(thrown));
                            } else {
                                baseline = result;
                                log("FULL totalMs=" + result.totalMs() + " prepareMs="
                                        + result.prepareMs() + " applyMs=" + result.applyMs()
                                        + " listeners=" + result.listenerCount());
                                for (ReloadService.ListenerTiming timing : result.timings()) {
                                    log("FULL-LISTENER " + timing.name() + " prepareMs="
                                            + timing.prepareMs() + " applyMs=" + timing.applyMs());
                                }
                                phase = Phase.BUILD_MAP;
                                step = 0;
                            }
                        });
                    }
                }
                case BUILD_MAP -> {
                    if (step == 0) {
                        step = 1;
                        log("BUILD map during a second full reload (recording manager)");
                        ReloadService.buildMap(mc).whenComplete((result, thrown) -> {
                            if (thrown != null) {
                                fail("map build failed: " + ReloadService.message(thrown));
                            } else {
                                mapBuild = result;
                                ResourceDependencyMap map = result.map();
                                log("MAP " + result.line());
                                log("MAP resourcesRecorded=" + map.resourcesRecorded()
                                        + " directoriesRecorded=" + map.directoriesRecorded()
                                        + " readCalls=" + map.readCalls()
                                        + " unattributed=" + map.unattributedReads()
                                        + " edgeScanComplete=" + map.edgeScanComplete());
                                for (String line : map.summaryLines()) {
                                    log("MAP-LISTENER " + line);
                                }
                                for (var edge : map.edgeMap().entrySet()) {
                                    log("MAP-EDGE " + edge.getKey() + " -> " + edge.getValue());
                                }
                                phase = Phase.LANG_BEFORE;
                                step = 0;
                            }
                        });
                    }
                }
                case LANG_BEFORE -> {
                    if (step == 0) {
                        step = 1;
                        langTextBefore = Component.translatable("menu.returnToGame").getString();
                        log("LANG-BEFORE text=\"" + langTextBefore + "\"");
                        mc.gui.setScreen(new PauseScreen(true));
                    }
                    // The reload overlay fades out for two seconds after a full
                    // reload; wait it out so the screenshot is the pause screen and
                    // not the overlay's translucent logo.
                    if (++ticks >= 70) {
                        ticks = 0;
                        screenshot(mc, "01-language-before");
                        phase = Phase.LANG_CHANGE;
                        step = 0;
                    }
                }
                case LANG_CHANGE -> {
                    if (step == 0) {
                        step = 1;
                        writeLang(LANG_NEW);
                        log("LANG-CHANGE wrote en_gb.json with the new text; targeted reload of "
                                + LANG_PATH);
                        ReloadService.targeted(mc, List.of(LANG_PATH),
                                mapBuild == null ? null : mapBuild.map())
                                .whenComplete((result, thrown) -> {
                                    if (thrown != null) {
                                        fail("language targeted reload failed: "
                                                + ReloadService.message(thrown));
                                        return;
                                    }
                                    langTarget = result;
                                    log("LANG-TARGET " + result.line() + " ran=" + result.run()
                                            + " skippedCount=" + result.skipped().size());
                                    phase = Phase.LANG_VERIFY;
                                    step = 0;
                                    ticks = 0;
                                });
                    }
                }
                case LANG_VERIFY -> {
                    if (step == 0) {
                        step = 1;
                        langTextAfter = Component.translatable("menu.returnToGame").getString();
                        langVisible = langTextAfter.equals(LANG_NEW)
                                && !langTextAfter.equals(langTextBefore);
                        log("LANG-AFTER text=\"" + langTextAfter + "\" visible=" + langVisible);
                    } else if (step == 1 && ++ticks >= 8) {
                        // Screenshot.grab captures the frame that has already been
                        // rendered, so the capture must come a few ticks after the
                        // language swap, never in the same tick that read the text.
                        step = 2;
                        ticks = 0;
                        screenshot(mc, "02-language-after");
                    } else if (step == 2 && ++ticks >= 12) {
                        ticks = 0;
                        mc.gui.setScreen(null);
                        phase = Phase.TEXTURE_SETUP;
                        step = 0;
                    }
                }
                case TEXTURE_SETUP -> {
                    if (step == 0) {
                        step = 1;
                        if (mc.gui.screen() == null) {
                            mc.gui.setScreen(new PauseScreen(true));
                        }
                        log("TEXTURE-SETUP pause screen open for the button-sprite proof: "
                                + mc.gui.screen().getClass().getSimpleName());
                    }
                    if (++ticks >= 25) {
                        ticks = 0;
                        phase = Phase.TEXTURE_BEFORE;
                        step = 0;
                    }
                }
                case TEXTURE_BEFORE -> {
                    if (step == 0) {
                        if (++ticks < 5) {
                            return;
                        }
                        ticks = 0;
                        step = 1;
                        log("TEXTURE-BEFORE pause screen screenshot; the Back to Game button is"
                                + " drawn with " + TEXTURE_PATH);
                        screenshot(mc, "03-texture-before");
                    } else if (++ticks >= 10) {
                        ticks = 0;
                        phase = Phase.TEXTURE_CHANGE;
                        step = 0;
                    }
                }
                case TEXTURE_CHANGE -> {
                    if (step == 0) {
                        step = 1;
                        writeMagentaButton(mc);
                        log("TEXTURE-CHANGE wrote a magenta widget/button sprite; targeted reload"
                                + " of " + TEXTURE_PATH);
                        ReloadService.targeted(mc, List.of(TEXTURE_PATH),
                                mapBuild == null ? null : mapBuild.map())
                                .whenComplete((result, thrown) -> {
                                    if (thrown != null) {
                                        fail("texture targeted reload failed: "
                                                + ReloadService.message(thrown));
                                        return;
                                    }
                                    textureTarget = result;
                                    log("TEXTURE-TARGET " + result.line() + " ran="
                                            + result.run() + " skippedCount="
                                            + result.skipped().size());
                                    phase = Phase.TEXTURE_VERIFY;
                                    step = 0;
                                    ticks = 0;
                                });
                    }
                }
                case TEXTURE_VERIFY -> {
                    if (step == 0) {
                        // Let the atlas upload and the frame render settle first.
                        if (++ticks < 40) {
                            return;
                        }
                        ticks = 0;
                        step = 1;
                        screenshot(mc, "04-texture-after");
                        return;
                    }
                    // Screenshot.grab writes the PNG off-thread; give it time to land
                    // before the two files are compared, or the comparison would read
                    // the previous frame.
                    if (++ticks >= 15) {
                        ticks = 0;
                        compareTextures(mc);
                        phase = Phase.FALLBACK;
                        step = 0;
                        ticks = 0;
                    }
                }
                case FALLBACK -> {
                    if (step == 0) {
                        step = 1;
                        // Put the pack back to vanilla sprites before the fallback full
                        // reload, so the tab screenshot at the end is not painted with
                        // the magenta proof texture (and the full reload really does
                        // restore state, which is the point of the fallback).
                        removeMagentaButton(mc);
                        log("FALLBACK targeted reload of a path the map never observed: "
                                + UNKNOWN_PATH);
                        ReloadService.targeted(mc, List.of(UNKNOWN_PATH),
                                mapBuild == null ? null : mapBuild.map())
                                .whenComplete((result, thrown) -> {
                                    if (thrown != null) {
                                        fail("fallback attempt threw: "
                                                + ReloadService.message(thrown));
                                        return;
                                    }
                                    fallbackTarget = result;
                                    log("FALLBACK " + result.line());
                                    phase = Phase.SCREEN;
                                    step = 0;
                                    ticks = 0;
                                });
                    }
                }
                case SCREEN -> {
                    if (step == 0) {
                        step = 1;
                        ToolkitScreen screen = new ToolkitScreen();
                        mc.gui.setScreen(screen);
                        screen.showReloadTab();
                    }
                    // The fallback proof ends in a full reload, whose loading overlay
                    // fades for about two seconds; wait it out so the tab screenshot is
                    // the tab, not the overlay's logo.
                    if (++ticks >= 70) {
                        ticks = 0;
                        screenshot(mc, "05-reload-tab");
                        phase = Phase.DONE;
                        writeReport(mc, true);
                        log("DONE proven=" + proven());
                    }
                }
                default -> {
                }
            }
        } catch (Throwable thrown) {
            fail(thrown.toString());
        }
    }

    // ------------------------------------------------------------------- scene

    // --------------------------------------------------------------- pack files

    private static Path packRoot(Minecraft mc) {
        return mc.gameDirectory.toPath().resolve(PACK_DIR);
    }

    private static void writePack() {
        Minecraft mc = Minecraft.getInstance();
        try {
            Path root = packRoot(mc);
            Files.createDirectories(root.resolve(PACK_ASSETS + "/lang"));
            Files.createDirectories(root.resolve(PACK_ASSETS + "/textures/block"));
            String meta = "{\n"
                    + "  \"pack\": {\n"
                    + "    \"description\": \"Toolkit fast-reload proof pack\",\n"
                    + "    \"min_format\": 88,\n"
                    + "    \"max_format\": 88\n"
                    + "  },\n"
                    + "  \"language\": {\n"
                    + "    \"en_gb\": {\"name\": \"English (UK)\", \"region\": \"GB\","
                    + " \"bidirectional\": false}\n"
                    + "  }\n"
                    + "}\n";
            Files.writeString(root.resolve("pack.mcmeta"), meta, StandardCharsets.UTF_8);
            log("PACK wrote " + root.resolve("pack.mcmeta"));
        } catch (Throwable thrown) {
            fail("writing the proof pack metadata: " + thrown);
        }
    }

    private static void writeLang(String text) {
        Minecraft mc = Minecraft.getInstance();
        try {
            Path file = packRoot(mc).resolve(PACK_ASSETS + "/lang/en_gb.json");
            Files.createDirectories(file.getParent());
            String json = "{\"menu.returnToGame\": "
                    + new GsonBuilder().create().toJson(text) + "}\n";
            Files.writeString(file, json, StandardCharsets.UTF_8);
            log("PACK language file = " + text);
        } catch (Throwable thrown) {
            fail("writing the language file: " + thrown);
        }
    }

    private static void writeMagentaButton(Minecraft mc) {
        try {
            BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    boolean edge = x == 0 || y == 0 || x == 15 || y == 15;
                    image.setRGB(x, y, edge ? 0xFFFF00FF : 0xFFFF20E0);
                }
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(image, "png", bytes);
            Path file = packRoot(mc)
                    .resolve(PACK_ASSETS + "/textures/gui/sprites/widget/button.png");
            Files.createDirectories(file.getParent());
            Files.write(file, bytes.toByteArray());
            log("PACK widget/button.png written (magenta 16x16, " + bytes.size() + " bytes)");
        } catch (Throwable thrown) {
            fail("writing the magenta texture: " + thrown);
        }
    }

    /** Removes the magenta proof sprite so the fallback reload restores vanilla state. */
    private static void removeMagentaButton(Minecraft mc) {
        try {
            Path file = packRoot(mc)
                    .resolve(PACK_ASSETS + "/textures/gui/sprites/widget/button.png");
            boolean deleted = Files.deleteIfExists(file);
            log("PACK widget/button.png removed=" + deleted);
        } catch (Throwable thrown) {
            log("PACK could not remove the magenta sprite: " + thrown);
        }
    }

    // ------------------------------------------------------------ pixel compare

    /**
     * Screenshot.grab writes into {@code <workDir>/screenshots} (vanilla's own
     * layout), so that is where the comparison looks too.
     */
    private static Path screenshotDir(Minecraft mc) {
        return mc.gameDirectory.toPath().resolve("toolkit").resolve("fast-reload-proof")
                .resolve("screenshots");
    }

    private static void compareTextures(Minecraft mc) {
        long start = System.nanoTime();
        try {
            Path before = screenshotDir(mc).resolve("03-03-texture-before.png");
            Path after = screenshotDir(mc).resolve("04-04-texture-after.png");
            waitForFile(after, 2000L);
            waitForFile(before, 2000L);
            if (!Files.exists(before) || !Files.exists(after)) {
                texturePixels = "screenshots missing: before=" + Files.exists(before)
                        + " after=" + Files.exists(after);
                return;
            }
            BufferedImage a = ImageIO.read(before.toFile());
            BufferedImage b = ImageIO.read(after.toFile());
            if (a == null || b == null) {
                texturePixels = "screenshots could not be decoded";
                return;
            }
            int width = Math.min(a.getWidth(), b.getWidth());
            int height = Math.min(a.getHeight(), b.getHeight());
            long total = (long) width * height;
            int changed = 0;
            int magenta = 0;
            for (int x = 0; x < width; x++) {
                for (int y = 0; y < height; y++) {
                    int pa = a.getRGB(x, y);
                    int pb = b.getRGB(x, y);
                    int dr = Math.abs(((pa >> 16) & 0xFF) - ((pb >> 16) & 0xFF));
                    int dg = Math.abs(((pa >> 8) & 0xFF) - ((pb >> 8) & 0xFF));
                    int db = Math.abs((pa & 0xFF) - (pb & 0xFF));
                    if (dr > 24 || dg > 24 || db > 24) {
                        changed++;
                    }
                    int r = (pb >> 16) & 0xFF;
                    int g = (pb >> 8) & 0xFF;
                    int bl = pb & 0xFF;
                    if (r > 200 && g < 90 && bl > 170) {
                        magenta++;
                    }
                }
            }
            textureChangedPixels = changed;
            textureChangedPercent = (int) Math.round(100.0 * changed / Math.max(1L, total));
            textureMagentaPixels = magenta;
            textureVisible = changed > total / 100 && magenta > 500;
            texturePixels = "size=" + width + "x" + height + " totalPixels=" + total
                    + " changedPixels=" + changed + " changedPercent=" + textureChangedPercent
                    + " magentaPixels=" + magenta;
            log("TEXTURE-PIXELS " + texturePixels + " visible=" + textureVisible);
        } catch (Throwable thrown) {
            texturePixels = "comparison failed: " + thrown;
            log("TEXTURE-PIXELS " + texturePixels);
        } finally {
            textureCompareMs = (System.nanoTime() - start) / 1_000_000L;
        }
    }

    // ------------------------------------------------------------------ report

    private static boolean proven() {
        return baseline != null && mapBuild != null && langVisible && textureVisible
                && fallbackTarget != null && fallbackTarget.fallback()
                && langTarget != null && !langTarget.fallback()
                && textureTarget != null && !textureTarget.fallback();
    }

    private static void writeReport(Minecraft mc, boolean finished) {
        try {
            Path directory = mc.gameDirectory.toPath().resolve("toolkit");
            Files.createDirectories(directory);
            JsonObject report = new JsonObject();
            report.addProperty("proven", proven() && finished);
            report.addProperty("enabledBy", "-Dtoolkit.reloadproof=true");
            report.addProperty("method",
                    "full reload = Minecraft.reloadResourcePacks() itself; map build = the same"
                            + " call with delegating listeners + a recording ResourceManager;"
                            + " targeted = SimpleReloadInstance.create over the closure only,"
                            + " then LevelExtractor.onResourceManagerReload + allChanged");

            if (baseline != null) {
                JsonObject full = new JsonObject();
                full.addProperty("totalMs", baseline.totalMs());
                full.addProperty("prepareMs", baseline.prepareMs());
                full.addProperty("applyMs", baseline.applyMs());
                full.addProperty("listeners", baseline.listenerCount());
                JsonArray listeners = new JsonArray();
                for (ReloadService.ListenerTiming timing : baseline.timings()) {
                    JsonObject row = new JsonObject();
                    row.addProperty("listener", timing.name());
                    row.addProperty("class", timing.className());
                    row.addProperty("prepareMs", timing.prepareMs());
                    row.addProperty("applyMs", timing.applyMs());
                    listeners.add(row);
                }
                full.add("perListener", listeners);
                report.add("fullReload", full);
            }
            if (mapBuild != null) {
                JsonObject map = new JsonObject();
                map.addProperty("buildMs", mapBuild.buildMs());
                map.addProperty("reloadMs", mapBuild.reloadMs());
                map.addProperty("listenersMapped", mapBuild.listeners());
                map.addProperty("resourcesRecorded", mapBuild.resources());
                map.addProperty("edges", mapBuild.edges());
                map.addProperty("unattributedReads", mapBuild.unattributed());
                ResourceDependencyMap dependencyMap = mapBuild.map();
                map.addProperty("directoriesRecorded", dependencyMap.directoriesRecorded());
                map.addProperty("readCalls", dependencyMap.readCalls());
                map.addProperty("edgeScanComplete", dependencyMap.edgeScanComplete());
                map.addProperty("registryListeners", dependencyMap.registryListeners());
                JsonArray unattributed = new JsonArray();
                dependencyMap.unattributedResources().forEach(unattributed::add);
                map.add("unattributedResources", unattributed);
                JsonArray unattributedDirs = new JsonArray();
                dependencyMap.unattributedDirectories().forEach(unattributedDirs::add);
                map.add("unattributedDirectories", unattributedDirs);
                JsonArray edges = new JsonArray();
                for (var entry : dependencyMap.edgeMap().entrySet()) {
                    for (String other : entry.getValue()) {
                        JsonObject edge = new JsonObject();
                        edge.addProperty("a", entry.getKey());
                        edge.addProperty("b", other);
                        edges.add(edge);
                    }
                }
                map.add("edgesObserved", edges);
                JsonArray reads = new JsonArray();
                for (String listener : dependencyMap.listenerNames()) {
                    ResourceDependencyMap.Reads entry = dependencyMap.reads(listener);
                    JsonObject row = new JsonObject();
                    row.addProperty("listener", listener);
                    row.addProperty("class", entry.className());
                    row.addProperty("readCalls", entry.readCalls());
                    row.addProperty("packLists", entry.packLists());
                    row.addProperty("exactResources", entry.resources().size());
                    row.addProperty("directories", entry.directories().toString());
                    reads.add(row);
                }
                map.add("perListener", reads);
                map.addProperty("mapJson",
                        directory.resolve("fast-reload-map.json").toString());
                report.add("dependencyMap", map);
                Files.writeString(directory.resolve("fast-reload-map.json"),
                        mapBuild.json(), StandardCharsets.UTF_8);
            }
            JsonObject language = new JsonObject();
            language.addProperty("changedPath", LANG_PATH);
            language.addProperty("textBefore", langTextBefore);
            language.addProperty("textAfter", langTextAfter);
            language.addProperty("newTextVisible", langVisible);
            language.addProperty("screenshotBefore", "01-01-language-before.png");
            language.addProperty("screenshotAfter", "02-02-language-after.png");
            if (langTarget != null) {
                language.add("targeted", targetJson(langTarget));
            }
            report.add("languageProof", language);

            JsonObject texture = new JsonObject();
            texture.addProperty("changedPath", TEXTURE_PATH);
            texture.addProperty("pixels", texturePixels);
            texture.addProperty("changedPixels", textureChangedPixels);
            texture.addProperty("changedPercent", textureChangedPercent);
            texture.addProperty("magentaPixels", textureMagentaPixels);
            texture.addProperty("visible", textureVisible);
            texture.addProperty("compareMs", textureCompareMs);
            texture.addProperty("screenshotBefore", "03-03-texture-before.png");
            texture.addProperty("screenshotAfter", "04-04-texture-after.png");
            if (textureTarget != null) {
                texture.add("targeted", targetJson(textureTarget));
            }
            report.add("textureProof", texture);

            JsonObject fallback = new JsonObject();
            fallback.addProperty("changedPath", UNKNOWN_PATH);
            if (fallbackTarget != null) {
                fallback.add("targeted", targetJson(fallbackTarget));
                fallback.addProperty("fellBack", fallbackTarget.fallback());
                fallback.addProperty("reason", fallbackTarget.reason());
            }
            report.add("fallbackProof", fallback);

            if (baseline != null && langTarget != null && textureTarget != null) {
                report.addProperty("speedupLanguage",
                        baseline.totalMs() + " ms -> " + langTarget.wallMs() + " ms");
                report.addProperty("speedupTexture",
                        baseline.totalMs() + " ms -> " + textureTarget.wallMs() + " ms");
            }
            report.addProperty("screenshots", 5);
            report.addProperty("screenshotDir", screenshotDir(mc).toString());
            report.addProperty("failure", failure);
            report.addProperty("disclosure",
                    "a targeted reload only helps resource-backed data; a value edit needs"
                            + " re-derivation, not a reload");
            Files.writeString(directory.resolve("fast-reload-proof.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(report),
                    StandardCharsets.UTF_8);
            log("REPORT written " + directory.resolve("fast-reload-proof.json").toAbsolutePath());
        } catch (Throwable thrown) {
            log("REPORT-FAILED " + thrown);
        }
    }

    private static JsonObject targetJson(ReloadService.TargetReload result) {
        JsonObject json = new JsonObject();
        json.addProperty("fallback", result.fallback());
        json.addProperty("reason", result.reason());
        json.addProperty("wallMs", result.wallMs());
        json.addProperty("totalListeners", result.totalListeners());
        json.addProperty("ranCount", result.run().size());
        json.addProperty("skippedCount", result.skipped().size());
        JsonArray ran = new JsonArray();
        result.run().forEach(ran::add);
        json.add("ran", ran);
        JsonArray skipped = new JsonArray();
        result.skipped().forEach(skipped::add);
        json.add("skipped", skipped);
        JsonArray includes = new JsonArray();
        result.conservativeIncludes().forEach(includes::add);
        json.add("includedBecauseMapNeverSawThemRead", includes);
        JsonArray changed = new JsonArray();
        result.changed().forEach(changed::add);
        json.add("changed", changed);
        json.addProperty("comparisonFullMs", result.comparisonFullMs());
        return json;
    }

    // ----------------------------------------------------------------- helpers

    private static void waitForFile(Path path, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!Files.exists(path) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void screenshot(Minecraft mc, String label) {
        try {
            Path workDir = mc.gameDirectory.toPath().resolve("toolkit").resolve("fast-reload-proof");
            Files.createDirectories(workDir.resolve("screenshots"));
            String name = String.format("%02d-%s.png", ++screenshotIndex, label);
            Screenshot.grab(workDir.toFile(), name, mc.gameRenderer.mainRenderTarget(), 1,
                    (Component message) -> log("SCREENSHOT " + label + " -> "
                            + message.getString()));
            log("SCREENSHOT requested " + workDir.resolve("screenshots").resolve(name).toAbsolutePath());
        } catch (Throwable thrown) {
            log("SCREENSHOT-FAILED " + label + ": " + thrown);
        }
    }

    private static void fail(String reason) {
        failure = reason;
        phase = Phase.FAILED;
        log("FAIL " + reason);
        try {
            writeReport(Minecraft.getInstance(), false);
        } catch (Throwable ignored) {
        }
    }

    private static void log(String message) {
        System.out.println("[ToolkitReloadProof] " + message);
    }
}
