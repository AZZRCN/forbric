package dev.toolkit.core.automation;

/**
 * One tick of generated movement input. The client turns this into the same
 * {@code Input} key-press record a keyboard produces; nothing here teleports the
 * player or writes a position packet by hand.
 */
public record MoveIntent(float yaw, boolean forward, boolean jump, boolean sneak, String note) {

    public static final MoveIntent IDLE = new MoveIntent(0.0F, false, false, false, "idle");

    public MoveIntent withYaw(float newYaw) {
        return new MoveIntent(newYaw, this.forward, this.jump, this.sneak, this.note);
    }

    public MoveIntent stopped(String why) {
        return new MoveIntent(this.yaw, false, false, false, why);
    }
}
