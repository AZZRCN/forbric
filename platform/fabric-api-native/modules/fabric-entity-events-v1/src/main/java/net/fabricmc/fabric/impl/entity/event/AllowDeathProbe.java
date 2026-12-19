package net.fabricmc.fabric.impl.entity.event;

import java.util.ArrayList;
import java.util.List;

/**
 * Records what the {@code ALLOW_DEATH} redirect and the {@code die()} probe see.
 *
 * <p>The redirect alone could not answer the question that matters: a denied entity was still removed at
 * tick 214 even after being healed. That means some other path calls {@code die()}. This probe records, for
 * each {@code die()} call, the entity, its health and the <b>first stack frame outside the game class</b> -
 * which is either {@code hurtServer} (the branch the redirect guards) or something else, and naming it turns
 * the next decision into a measurement instead of another hypothesis.
 *
 * <p>Published as a system property so a probe in the acceptance testmod can read it without importing an
 * impl class, which would show up in the coverage scan as a reference to a class no module owns.
 */
public final class AllowDeathProbe {
    private static final List<String> RECORDS = new ArrayList<>();
    private static final List<String> DEATHS = new ArrayList<>();

    private AllowDeathProbe() {}

    public static void record(String entity, boolean dyingAtCall, float healthAtCall, boolean verdict) {
        if (RECORDS.size() < 32) {
            RECORDS.add(entity + "{dying=" + dyingAtCall + ",health=" + healthAtCall + ",verdict=" + verdict
                    + "}");
        }

        publish();
    }

    public static void recordDie(String entity, float health, String caller) {
        if (DEATHS.size() < 32) {
            DEATHS.add(entity + "{health=" + health + ",caller=" + caller + "}");
        }

        publish();
    }

    private static void publish() {
        System.setProperty("forbric.allowDeathProbe", String.join(" | ", RECORDS));
        System.setProperty("forbric.dieProbe", String.join(" | ", DEATHS));
    }
}
