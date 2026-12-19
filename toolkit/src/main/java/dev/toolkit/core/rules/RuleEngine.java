package dev.toolkit.core.rules;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The rules engine: owns the named rules, their persisted toggles, the global
 * kill switch, and the only apply/clear path.
 *
 * <p>Invariants:
 * <ul>
 *   <li>turning a rule on applies its attribute modifiers, raises its flag and
 *       activates its behaviour; doing it twice changes nothing observable;</li>
 *   <li>turning it off removes the modifiers, lowers the flag and deactivates
 *       its behaviour, restoring the base attribute value;</li>
 *   <li>the kill switch clears every effect but keeps the toggles, so turning it
 *       back off restores exactly the previous set.</li>
 * </ul>
 *
 * <p>This class has no Minecraft dependency; the client supplies a
 * {@link RuleEnvironment}. That is what lets the offline self-test cover the
 * state machine, persistence and clear-restores guarantees.
 */
public final class RuleEngine {

    private final List<Rule> rules = new ArrayList<>();
    private final Map<String, Rule> byId = new LinkedHashMap<>();
    private final RuleEnvironment environment;
    private final Path configPath;
    /**
     * Ids whose effects are currently applied. {@code reapplyAll} runs every
     * second and must not "clear" a rule that was never on: a behaviour's
     * {@code deactivate} can have a real cost (x-ray's rebuilds every chunk
     * section around the player), so clearing an unapplied rule is not free.
     */
    private final Set<String> applied = new LinkedHashSet<>();
    private RuleConfig config = new RuleConfig();
    private Runnable changeListener = () -> {};

    public RuleEngine(List<Rule> rules, RuleEnvironment environment, Path configPath) {
        for (Rule rule : rules) {
            if (this.byId.putIfAbsent(rule.id(), rule) != null) {
                throw new IllegalArgumentException("duplicate rule id: " + rule.id());
            }
            this.rules.add(rule);
        }
        this.environment = environment;
        this.configPath = configPath;
    }

    public List<Rule> rules() {
        return Collections.unmodifiableList(this.rules);
    }

    public Rule rule(String id) {
        return this.byId.get(id);
    }

    public RuleEnvironment environment() {
        return this.environment;
    }

    public Path configPath() {
        return this.configPath;
    }

    public void setChangeListener(Runnable listener) {
        this.changeListener = listener == null ? () -> {} : listener;
    }

    public boolean enabled(String id) {
        Rule rule = this.byId.get(id);
        return rule != null && rule.enabled();
    }

    public boolean killSwitch() {
        return this.config.killSwitch;
    }

    /** Number of rules whose effects are live right now (0 while killed). */
    public int activeCount() {
        if (this.config.killSwitch) {
            return 0;
        }
        int count = 0;
        for (Rule rule : this.rules) {
            if (rule.enabled()) {
                count++;
            }
        }
        return count;
    }

    /**
     * Reads the config file and applies the saved state. Safe to call at startup
     * and after a world join; effects already present are updated, not doubled.
     */
    public void load() {
        this.config = RuleConfig.read(this.configPath);
        for (Rule rule : this.rules) {
            rule.setEnabled(Boolean.TRUE.equals(this.config.enabled.get(rule.id())));
        }
        log("loaded " + this.configPath + " rules=" + this.rules.size()
                + " enabled=" + enabledIds() + " killSwitch=" + this.config.killSwitch);
        if (this.config.killSwitch) {
            clearAllEffects();
        } else {
            applyEnabled();
        }
        this.changeListener.run();
    }

    public void save() {
        this.config.enabled.clear();
        for (Rule rule : this.rules) {
            this.config.enabled.put(rule.id(), rule.enabled());
        }
        // A headless run (the self test, or any environment without a game config directory) has no
        // path to write to. Persisting the toggles is a convenience, never a reason to fail a caller.
        if (this.configPath == null) {
            return;
        }
        try {
            this.config.write(this.configPath);
        } catch (IOException failure) {
            log("config write FAILED " + this.configPath + ": " + failure);
        }
    }

    /**
     * Toggles a rule. Returns {@code true} when an effect change happened (the
     * rule is now active), false when it is saved but suppressed by the kill
     * switch. Unknown ids are refused loudly, never silently created.
     */
    public boolean setEnabled(String id, boolean enabled) {
        Rule rule = this.byId.get(id);
        if (rule == null) {
            throw new IllegalArgumentException("unknown rule id: " + id);
        }
        if (rule.enabled() == enabled) {
            // Idempotent toggle: still persist in case the config file was lost.
            this.save();
            return enabled && !this.config.killSwitch;
        }
        rule.setEnabled(enabled);
        if (enabled) {
            if (!this.config.killSwitch) {
                apply(rule);
            } else {
                log("rule " + id + " saved ON but kept cleared by the kill switch");
            }
        } else {
            clear(rule);
        }
        this.save();
        log((enabled ? "ENABLE " : "DISABLE ") + id + " badge=" + rule.badge().label()
                + " reach=" + rule.reach().label() + " active=" + activeCount());
        this.changeListener.run();
        return enabled && !this.config.killSwitch;
    }

    public void toggle(String id) {
        setEnabled(id, !enabled(id));
    }

    /**
     * Global kill switch: clear every effect immediately but remember the
     * toggles. Turning it off re-applies the remembered set.
     */
    public void setKillSwitch(boolean killed) {
        if (this.config.killSwitch == killed) {
            return;
        }
        this.config.killSwitch = killed;
        if (killed) {
            clearAllEffects();
        } else {
            applyEnabled();
        }
        this.save();
        log("killSwitch=" + killed + " active=" + activeCount());
        this.changeListener.run();
    }

    /**
     * Re-applies the enabled set. Called after a world join or respawn, when the
     * player/attribute instances are new and the old modifiers are gone.
     * Idempotent by construction.
     */
    public void reapplyAll() {
        if (this.config.killSwitch) {
            clearAllEffects();
            return;
        }
        applyEnabled();
        this.changeListener.run();
    }

    /** Per-tick behaviour hook; does nothing while the kill switch is on. */
    public void tick() {
        if (this.config.killSwitch) {
            return;
        }
        for (Rule rule : this.rules) {
            if (rule.enabled()) {
                RuleBehavior behavior = rule.behavior();
                if (behavior != null) {
                    behavior.tick(this.environment);
                }
            }
        }
    }

    public List<String> enabledIds() {
        List<String> ids = new ArrayList<>();
        for (Rule rule : this.rules) {
            if (rule.enabled()) {
                ids.add(rule.id());
            }
        }
        return ids;
    }

    private void applyEnabled() {
        for (Rule rule : this.rules) {
            if (rule.enabled()) {
                apply(rule);
            } else {
                // Clear stray effects from an earlier world/session, not just the
                // rules the player last toggled off in this JVM.
                clear(rule);
            }
        }
    }

    private void apply(Rule rule) {
        for (AttributeEffect effect : rule.attributes()) {
            this.environment.addModifier(effect);
        }
        if (rule.flag() != null) {
            this.environment.setFlag(rule.flag(), true);
        }
        // activate() is a transition hook, not a per-second one. reapplyAll runs
        // every 20 ticks; calling x-ray's activate() each time would recompile
        // every chunk section around the player once a second.
        boolean firstApplication = this.applied.add(rule.id());
        RuleBehavior behavior = rule.behavior();
        if (behavior != null && firstApplication) {
            behavior.activate(this.environment);
        }
    }

    private void clear(Rule rule) {
        // Only tear down what is actually live. Without this, every reapplyAll
        // delegated a deactivate() to every disabled rule once per second.
        if (!this.applied.remove(rule.id())) {
            return;
        }
        if (rule.flag() != null) {
            this.environment.setFlag(rule.flag(), false);
        }
        RuleBehavior behavior = rule.behavior();
        if (behavior != null) {
            behavior.deactivate(this.environment);
        }
        for (AttributeEffect effect : rule.attributes()) {
            this.environment.removeModifier(effect);
        }
    }

    private void clearAllEffects() {
        for (Rule rule : this.rules) {
            clear(rule);
        }
    }

    private void log(String message) {
        this.environment.log(message);
    }
}
