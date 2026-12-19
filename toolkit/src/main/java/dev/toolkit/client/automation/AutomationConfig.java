package dev.toolkit.client.automation;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Small persisted settings file for this lane: the first-use confirmation, the
 * motion-shaping toggle, and the physics-tuning values.
 *
 * <p>Deliberately separate from the rules config: automation is not a rule
 * toggle (the kill switch is still the rules engine's), and the physics panel is
 * a tuning surface rather than a cheat rule.
 */
public final class AutomationConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static AutomationConfig current;

    public boolean confirmed;
    public boolean shaping = true;
    /** Percent, applied as ADD_MULTIPLIED_TOTAL to the GRAVITY attribute. */
    public double gravityPercent;
    /** Percent, applied as ADD_MULTIPLIED_TOTAL to FRICTION_MODIFIER. */
    public double frictionPercent;
    /** Percent, applied as ADD_MULTIPLIED_TOTAL to AIR_DRAG_MODIFIER. */
    public double airDragPercent;
    /** Blocks added to STEP_HEIGHT. */
    public double stepHeightAdd;
    /** Added to JUMP_STRENGTH. */
    public double jumpStrengthAdd;
    /** Hard cap on downward velocity in blocks/tick; 3.92 is the vanilla terminal speed. */
    public double maxFallSpeed = 3.92;

    public static AutomationConfig get(Minecraft mc) {
        if (current == null) {
            current = load(mc);
        }
        return current;
    }

    public static Path path(Minecraft mc) {
        return mc.gameDirectory.toPath().resolve("toolkit").resolve("automation.json");
    }

    private static AutomationConfig load(Minecraft mc) {
        Path file = path(mc);
        if (!Files.isRegularFile(file)) {
            return new AutomationConfig();
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            AutomationConfig parsed = GSON.fromJson(text, AutomationConfig.class);
            return parsed == null ? new AutomationConfig() : parsed;
        } catch (IOException | RuntimeException failure) {
            System.out.println("[ToolkitAutomation] config read failed " + file + ": " + failure);
            return new AutomationConfig();
        }
    }

    public void save(Minecraft mc) {
        Path file = path(mc);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            System.out.println("[ToolkitAutomation] config write failed " + file + ": " + failure);
        }
    }

    public boolean anyPhysicsValue() {
        return Math.abs(this.gravityPercent) > 1.0E-6
                || Math.abs(this.frictionPercent) > 1.0E-6
                || Math.abs(this.airDragPercent) > 1.0E-6
                || Math.abs(this.stepHeightAdd) > 1.0E-6
                || Math.abs(this.jumpStrengthAdd) > 1.0E-6
                || this.maxFallSpeed < 3.919;
    }

    public void resetPhysics() {
        this.gravityPercent = 0;
        this.frictionPercent = 0;
        this.airDragPercent = 0;
        this.stepHeightAdd = 0;
        this.jumpStrengthAdd = 0;
        this.maxFallSpeed = 3.92;
    }

    /** Test/restart helper: forget the in-memory copy so it is re-read from disk. */
    public static void invalidate() {
        current = null;
    }
}
