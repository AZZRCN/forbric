package dev.toolkit.client.surgery;

import com.google.gson.Gson;
import dev.toolkit.client.ToolkitScreen;
import dev.toolkit.core.surgery.SurgeryEntry;
import dev.toolkit.core.surgery.SurgeryProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * In-game evidence driver for method surgery.
 *
 * <p>Only started with {@code -Dtoolkit.surgery.proof=true}. It measures an
 * <b>observable consumer</b>, not the processor's intention:
 *
 * <pre>
 *   new ItemStack(Items.DIAMOND).getMaxStackSize()   // consumer method
 *   Items.DIAMOND.getDefaultMaxStackSize()           // independent vanilla value
 *   new ItemStack(Items.DIAMOND).isStackable()       // second consumer effect
 * </pre>
 *
 * With the profile active, {@code getMaxStackSize()} must return {@code 1} while
 * the independent item value stays {@code 64} and {@code isStackable()} becomes
 * {@code false}. With the entry reverted and a fresh JVM, the method must return
 * {@code 64} again. The report says which phase it observed; it never claims a
 * revert happened in the same JVM.
 */
public final class SurgeryProof {

    private static final String ENABLED = "toolkit.surgery.proof";
    private static final Gson GSON = new Gson();
    private static final Map<String, Object> REPORT = new LinkedHashMap<>();
    private static final String OWNER = "net.minecraft.world.item.ItemStack";
    private static final String METHOD = "getMaxStackSize";
    private static final String DESCRIPTOR = "()I";
    private static final String KEY = OWNER + "#" + METHOD + DESCRIPTOR;

    private static boolean finished;
    private static int ticks;
    private static int step;
    private static int waitUntil;

    private SurgeryProof() {}

    public static void tick(Minecraft minecraft) {
        if (finished || !Boolean.getBoolean(ENABLED)) {
            return;
        }
        if (minecraft.level == null || minecraft.player == null) {
            return;
        }
        ticks++;
        if (ticks < waitUntil) {
            return;
        }
        switch (step) {
            case 0 -> {
                measure(minecraft);
                openEvidenceScreen(minecraft);
                step = 1;
                waitUntil = ticks + 15;
            }
            case 1 -> {
                boolean requested = grab(minecraft);
                REPORT.put("screenshotRequested", requested);
                step = 2;
                waitUntil = ticks + 20;
            }
            case 2 -> {
                boolean exists = Files.isRegularFile(minecraft.gameDirectory.toPath()
                        .resolve("screenshots").resolve("01-surgery.png"));
                REPORT.put("screenshot", exists);
                REPORT.put("screenshotFile", "screenshots/01-surgery.png");
                boolean proven = Boolean.TRUE.equals(REPORT.get("proven"));
                write(minecraft);
                writeMarker(minecraft, proven, String.valueOf(REPORT.get("reason")));
                if (proven) {
                    System.out.println("[ToolkitSurgeryProof] PROOF-PASS phase="
                            + REPORT.get("phase") + " actual="
                            + REPORT.get("actualMaxStackSize") + " independent="
                            + REPORT.get("independentItemMaxStackSize") + " screenshot="
                            + exists);
                } else {
                    System.out.println("[ToolkitSurgeryProof] PROOF-FAILED reason="
                            + REPORT.get("reason") + " phase=" + REPORT.get("phase")
                            + " actual=" + REPORT.get("actualMaxStackSize")
                            + " independent=" + REPORT.get("independentItemMaxStackSize")
                            + " (the lane must not exit 0)");
                }
                finished = true;
            }
            default -> finished = true;
        }
    }

    private static void measure(Minecraft minecraft) {
        ItemStack stack = new ItemStack(Items.DIAMOND);
        int actual = stack.getMaxStackSize();
        // The independent vanilla value: this is NOT the patched method. The proof
        // is the divergence between the two, not merely that a number changed.
        int independent = stack.getItem().getDefaultMaxStackSize();
        boolean stackable = stack.isStackable();
        SurgeryProfile.Loaded loaded = SurgeryService.load(minecraft);
        boolean profileActive = loaded.profile().hasActive(KEY);
        int expected = profileActive ? 1 : independent;
        boolean proven = independent == 64 && actual == expected
                && (profileActive ? actual != independent : actual == independent);
        String reason;
        if (proven) {
            reason = "none";
        } else if (independent != 64) {
            reason = "independent-value-mismatch";
        } else if (profileActive && actual == independent) {
            // Apply phase, profile present, method still returns vanilla 64: FML did
            // not collect the processor (or the profile was not read). This is a
            // failed proof, never a pass with a warning.
            reason = "provider-not-collected";
        } else if (profileActive) {
            reason = "apply-mismatch";
        } else if (actual != independent) {
            reason = "stale-or-foreign-patch";
        } else {
            reason = "unexpected";
        }
        REPORT.put("phase", profileActive ? "apply" : "revert");
        REPORT.put("target", KEY);
        REPORT.put("profileActive", profileActive);
        REPORT.put("profilePath", SurgeryService.profilePath(minecraft).toString());
        REPORT.put("actualMaxStackSize", actual);
        REPORT.put("independentItemMaxStackSize", independent);
        REPORT.put("independentSource", "Items.DIAMOND.getDefaultMaxStackSize()");
        REPORT.put("isStackable", stackable);
        REPORT.put("expectedMaxStackSize", expected);
        REPORT.put("result", proven ? "PASS" : "FAIL");
        REPORT.put("proven", proven);
        REPORT.put("reason", reason);
        REPORT.put("failureCriteria",
                "apply PASS requires profileActive=true, actualMaxStackSize=1, "
                        + "independentItemMaxStackSize=64, isStackable=false; revert PASS "
                        + "requires profileActive=false, actual=64, independent=64, "
                        + "isStackable=true; apply with actual=64 is "
                        + "reason=provider-not-collected and is a FAILED proof");
        REPORT.put("inSessionRetransform", false);
        REPORT.put("note", "load-time processor; a fresh JVM is required for the revert");
        System.out.println("[ToolkitSurgeryProof] MEASURE phase="
                + REPORT.get("phase") + " actual=" + actual + " independent=" + independent
                + " stackable=" + stackable + " expected=" + expected
                + " proven=" + proven + " reason=" + reason);
        if (!proven) {
            System.out.println("[ToolkitSurgeryProof] PROOF-FAILED reason=" + reason
                    + " expected=" + expected + " actual=" + actual
                    + " independent=" + independent);
        }
    }

    private static void openEvidenceScreen(Minecraft minecraft) {
        ToolkitScreen screen = new ToolkitScreen();
        minecraft.gui.setScreen(screen);
        screen.showForEvidence("surgery", false);
        SurgeryTab tab = screen.surgeryTab();
        if (tab == null) {
            System.out.println("[ToolkitSurgeryProof] SCREEN-FAIL no surgery tab");
            return;
        }
        SurgeryProfile.Loaded loaded = SurgeryService.load(minecraft);
        String key = KEY;
        for (SurgeryEntry entry : loaded.profile().entries()) {
            if (entry.effectiveMode().active()) {
                key = entry.key();
                break;
            }
        }
        tab.selectMethodForEvidence(OWNER, METHOD, DESCRIPTOR);
        if (loaded.profile().hasActive(key)) {
            tab.selectEntryForEvidence(key);
            tab.selectMethodForEvidence(OWNER, METHOD, DESCRIPTOR);
        }
        // Leave the exact-method confirmation on screen; nothing is written until
        // Confirm is pressed, and the proof never presses it.
        tab.prepareStageForEvidence();
        REPORT.put("layout", screen.layoutReport());
        System.out.println("[ToolkitSurgeryProof] OPEN tab=surgery key=" + key);
    }

    private static boolean grab(Minecraft minecraft) {
        try {
            Files.createDirectories(minecraft.gameDirectory.toPath().resolve("screenshots"));
            Screenshot.grab(minecraft.gameDirectory, "01-surgery.png",
                    minecraft.gameRenderer.mainRenderTarget(), 1, message -> {});
            return true;
        } catch (Throwable failure) {
            System.out.println("[ToolkitSurgeryProof] GRAB-FAIL " + failure);
            return false;
        }
    }

    private static void write(Minecraft minecraft) {
        try {
            Path path = minecraft.gameDirectory.toPath().resolve("toolkit")
                    .resolve("surgery-proof.json");
            Files.createDirectories(path.getParent());
            try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                GSON.toJson(REPORT, writer);
            }
            System.out.println("[ToolkitSurgeryProof] REPORT " + path.toAbsolutePath());
        } catch (Exception failure) {
            System.out.println("[ToolkitSurgeryProof] REPORT-WRITE-FAIL " + failure);
        }
    }

    /**
     * A second, machine-checkable marker next to the JSON. The lane command reads
     * the JSON and refuses to exit 0 unless {@code proven} is true; this file is a
     * quick existence check for a human or a later collector.
     */
    private static void writeMarker(Minecraft minecraft, boolean proven, String reason) {
        try {
            Path dir = minecraft.gameDirectory.toPath().resolve("toolkit");
            Files.createDirectories(dir);
            Path marker = dir.resolve(proven ? "surgery-proof.PASS" : "surgery-proof.FAIL");
            Files.writeString(marker, "proven=" + proven + "\nreason=" + reason + "\n",
                    StandardCharsets.UTF_8);
        } catch (Exception failure) {
            System.out.println("[ToolkitSurgeryProof] MARKER-WRITE-FAIL " + failure);
        }
    }
}
