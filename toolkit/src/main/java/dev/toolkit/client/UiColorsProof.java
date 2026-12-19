package dev.toolkit.client;

import com.google.gson.Gson;
import dev.toolkit.client.rules.RulesClient;
import dev.toolkit.client.rules.RulesScreen;
import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.RuleEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * In-game evidence driver for the colour-coded status palette.
 *
 * <p>Only started with {@code -Dtoolkit.uicolors.proof=true}. It opens the real
 * rules screen with a rule selected and takes one screenshot, then writes the
 * palette and the badge-to-colour mapping to
 * {@code toolkit/ui-colors-proof.json}. It asserts nothing it did not observe:
 * {@code screenshot} is true only when the PNG exists on disk.
 */
public final class UiColorsProof {

    private static final String ENABLED = "toolkit.uicolors.proof";
    private static final Gson GSON = new Gson();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();

    private static boolean finished;
    private static int ticks;
    private static int step;
    private static int waitUntil;

    private UiColorsProof() {}

    public static void tick(Minecraft mc) {
        if (finished || !Boolean.getBoolean(ENABLED)) {
            return;
        }
        if (mc.level == null || mc.player == null) {
            return;
        }
        ticks++;
        if (ticks < waitUntil) {
            return;
        }
        RuleEngine rules = RulesClient.engine(mc);
        if (rules == null) {
            if (ticks % 100 == 0) {
                System.out.println("[ToolkitColorsProof] WAIT rules engine");
            }
            return;
        }
        switch (step) {
            case 0 -> {
                RulesScreen screen = new RulesScreen(rules);
                screen.selectForEvidence("long-reach");
                mc.gui.setScreen(screen);
                REPORT.put("palette", palette());
                REPORT.put("badgeColors", badgeColors());
                System.out.println("[ToolkitColorsProof] OPEN rules screen selected=long-reach");
                step = 1;
                waitUntil = ticks + 15;
            }
            case 1 -> {
                boolean requested = grab(mc);
                REPORT.put("screenshotRequested", requested);
                step = 2;
                waitUntil = ticks + 20;
            }
            case 2 -> {
                // Screenshot.grab writes asynchronously; the flag must come from the
                // file on disk, not from the request returning.
                boolean exists = Files.isRegularFile(mc.gameDirectory.toPath()
                        .resolve("screenshots").resolve("01-rules-colors.png"));
                REPORT.put("screenshot", exists);
                REPORT.put("screenshotFile", "screenshots/01-rules-colors.png");
                REPORT.put("proven", exists);
                write(mc);
                System.out.println("[ToolkitColorsProof] DONE screenshot=" + exists);
                finished = true;
            }
            default -> finished = true;
        }
    }

    private static Map<String, String> palette() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("ok", hex(UiColors.OK));
        out.put("warn", hex(UiColors.WARN));
        out.put("lock", hex(UiColors.LOCK));
        out.put("mod", hex(UiColors.MOD));
        out.put("noData", hex(UiColors.NO_DATA));
        out.put("neutral", hex(UiColors.NEUTRAL));
        return out;
    }

    private static Map<String, String> badgeColors() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Badge badge : Badge.values()) {
            out.put(badge.compact(), hex(UiColors.badge(badge)));
        }
        return out;
    }

    private static String hex(int argb) {
        return String.format("#%08X", argb);
    }

    private static boolean grab(Minecraft mc) {
        try {
            Files.createDirectories(mc.gameDirectory.toPath().resolve("screenshots"));
            Screenshot.grab(mc.gameDirectory, "01-rules-colors.png",
                    mc.gameRenderer.mainRenderTarget(), 1, message -> {});
            return true;
        } catch (Throwable failure) {
            System.out.println("[ToolkitColorsProof] GRAB-FAIL " + failure);
            return false;
        }
    }

    private static void write(Minecraft mc) {
        try {
            Path path = mc.gameDirectory.toPath().resolve("toolkit")
                    .resolve("ui-colors-proof.json");
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(REPORT, writer);
            }
            System.out.println("[ToolkitColorsProof] REPORT " + path.toAbsolutePath());
        } catch (Exception failure) {
            System.out.println("[ToolkitColorsProof] REPORT-WRITE-FAIL " + failure);
        }
    }
}
