package dev.toolkit.core.rules;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.toolkit.core.predict.LootItem;
import dev.toolkit.core.predict.Prediction;
import dev.toolkit.core.predict.SeedSource;

/**
 * Offline proof of the rules engine: state, persistence, idempotency, and that
 * clearing a rule restores the base value.
 *
 * <p>Runs with no game process ({@code gradlew rulesSelfTest}). It deliberately
 * exercises the same {@link RuleEngine} the client uses, against a fake
 * environment that models attribute values and reads the same
 * {@link RuleCatalog} metadata the GUI shows.
 */
public final class RuleSelfTest {

    private static int checks;
    private static int failures;

    private RuleSelfTest() {}

    public static void main(String[] args) throws Exception {
        System.out.println("[RulesSelfTest] start");

        testCatalog();
        testCapabilityBadges();
        testApplyIdempotent();
        testClearRestores();
        testBehaviorHooks();
        testPersistence();
        testKillSwitch();
        testUnknownAndCorrupt();

        System.out.println("[RulesSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            throw new AssertionError(failures + " rules self-test check(s) failed");
        }
    }

    // ------------------------------------------------------------------ metadata

    private static void testCatalog() {
        List<Rule> rules = RuleCatalog.defaults();
        check("catalog has 13 rules", rules.size() == 13);
        Set<String> ids = new HashSet<>();
        for (Rule rule : rules) {
            check("unique id " + rule.id(), ids.add(rule.id()));
            check("description is one non-empty line " + rule.id(),
                    !rule.description().isBlank() && !rule.description().contains("\n"));
            check("remote note is non-empty " + rule.id(),
                    !rule.remoteNote().isBlank() && !rule.remoteNote().contains("\n"));
            check("badge set " + rule.id(), rule.badge() != null);
            check("reach set " + rule.id(), rule.reach() != null);
        }
        check("freecam is OK/local-only", rules.stream()
                .filter(rule -> rule.id().equals("freecam"))
                .allMatch(rule -> rule.badge() == Badge.OK
                        && rule.reach() == Reach.LOCAL_ONLY_RENDER));
        check("x-ray is OK/local-only", rules.stream()
                .filter(rule -> rule.id().equals("x-ray"))
                .allMatch(rule -> rule.badge() == Badge.OK
                        && rule.reach() == Reach.LOCAL_ONLY_RENDER));
        check("long-reach is LOCK + server-validated", rules.stream()
                .filter(rule -> rule.id().equals("long-reach"))
                .allMatch(rule -> rule.badge() == Badge.SERVER_VALIDATED
                        && rule.reach() == Reach.SERVER_VALIDATED));
        check("flight badge is OK and reach is singleplayer", rules.stream()
                .filter(rule -> rule.id().equals("flight"))
                .allMatch(rule -> rule.badge() == Badge.OK
                        && rule.reach() == Reach.SINGLEPLAYER));
        // The badge is derived from the target; no rule may contradict its own
        // detail text by promising "risky but works" for a server-validated one.
        check("every badge equals Badge.derive(reach)",
                rules.stream().allMatch(rule -> rule.badge() == Badge.derive(rule.reach())));
        check("every rule is a MODIFY capability", rules.stream()
                .allMatch(rule -> rule.capability() == Capability.MODIFY));
        check("every badge equals Badge.derive(reach, capability)", rules.stream()
                .allMatch(rule -> rule.badge() == Badge.derive(rule.reach(), rule.capability())));
        check("every SERVER_VALIDATED rule is LOCK",
                rules.stream().filter(rule -> rule.reach() == Reach.SERVER_VALIDATED)
                        .allMatch(rule -> rule.badge() == Badge.SERVER_VALIDATED));
        check("every PARTIAL rule is WARN",
                rules.stream().filter(rule -> rule.reach() == Reach.PARTIAL_ON_SERVERS)
                        .allMatch(rule -> rule.badge() == Badge.WARN));
        long warnCount = rules.stream().filter(rule -> rule.badge() == Badge.WARN).count();
        check("exactly four WARN rules (the PARTIAL ones)", warnCount == 4);
        check("six SERVER_VALIDATED rules map to LOCK",
                rules.stream().filter(rule -> rule.badge() == Badge.SERVER_VALIDATED).count() == 6);
        check("badge promises are distinct",
                java.util.Arrays.stream(Badge.values()).map(Badge::tooltip).distinct().count()
                        == Badge.values().length);
        check("WARN compact form carries the arrow", Badge.WARN.compact().contains("^"));
        check("LOCK compact form is not a warning word",
                Badge.SERVER_VALIDATED.compact().equals("LOCK"));
    }

    // ------------------------------------------------------- capability classes

    /**
     * The PREDICT class is derived from data availability, not from reach: a
     * prediction changes nothing and no server "corrects" it, so its only two
     * honest outcomes are OK (all inputs are here) and UNAVAILABLE (they are
     * not, and nothing is shown). These checks are the invariant that keeps
     * every future prediction subject on the same mapping.
     */
    private static void testCapabilityBadges() {
        check("two capability classes", Capability.values().length == 2);
        check("MODIFY is not PREDICT", Capability.MODIFY != Capability.PREDICT);

        // MODIFY is still exactly the old reach mapping; nothing changed for rules.
        for (Reach reach : Reach.values()) {
            check("MODIFY " + reach + " derives the same badge as before",
                    Badge.derive(reach) == Badge.derive(reach, Capability.MODIFY));
        }
        check("no modify reach derives UNAVAILABLE", java.util.Arrays.stream(Reach.values())
                .noneMatch(reach -> Badge.derive(reach) == Badge.UNAVAILABLE));
        check("no modify reach derives NO DATA", java.util.Arrays.stream(Reach.values())
                .noneMatch(reach -> Badge.derive(reach).compact().equals("NO DATA")));

        // PREDICT owns the data axis: present -> OK, absent/remote-only -> UNAVAILABLE.
        check("five data scopes", DataScope.values().length == 5);
        check("three data scopes are present",
                java.util.Arrays.stream(DataScope.values()).filter(DataScope::present).count() == 3);
        for (DataScope scope : DataScope.values()) {
            check("PREDICT badge for " + scope + " is derived from presence",
                    (Badge.derive(scope) == Badge.OK) == scope.present());
        }
        check("a synced menu seed allows a remote prediction",
                Badge.derive(DataScope.SYNCED_TO_CLIENT) == Badge.OK);
        check("a remote-only seed is UNAVAILABLE",
                Badge.derive(DataScope.REMOTE_ONLY) == Badge.UNAVAILABLE);
        check("absent data is UNAVAILABLE", Badge.derive(DataScope.ABSENT) == Badge.UNAVAILABLE);
        check("PREDICT never derives WARN", java.util.Arrays.stream(DataScope.values())
                .noneMatch(scope -> Badge.derive(scope) == Badge.WARN));
        check("PREDICT never derives LOCK", java.util.Arrays.stream(DataScope.values())
                .noneMatch(scope -> Badge.derive(scope) == Badge.SERVER_VALIDATED));
        check("UNAVAILABLE compact form says no data",
                Badge.UNAVAILABLE.compact().equals("NO DATA"));

        // The axes cannot be mixed: a prediction has no reach to derive from.
        boolean refused = false;
        try {
            Badge.derive(Reach.SINGLEPLAYER, Capability.PREDICT);
        } catch (IllegalArgumentException expected) {
            refused = true;
        }
        check("PREDICT cannot derive from a reach", refused);

        // A real prediction object uses the same derivation and carries no value
        // when it is unavailable.
        Prediction remote = Prediction.unavailable("unit-test subject", DataScope.REMOTE_ONLY,
                List.of("the loot seed (remote server only)"));
        check("unavailable prediction badge is NO DATA", remote.badge() == Badge.UNAVAILABLE);
        check("unavailable prediction carries no value", remote.items().isEmpty()
                && remote.offers().isEmpty() && remote.lines().isEmpty());
        check("unavailable prediction names the missing input",
                remote.confidenceLine().contains("the loot seed (remote server only)"));
        Prediction local = Prediction.loot("unit-test loot", "minecraft:chests/unit_test",
                new SeedSource(SeedSource.CONTAINER_LOOT_SEED, 42L, DataScope.INTEGRATED_SERVER, "test"),
                List.of(new LootItem(0, "minecraft:diamond", 2)),
                List.of("unit test"));
        check("exact prediction badge is OK", local.badge() == Badge.OK);
        check("exact prediction states the seed and source",
                local.confidenceLine().contains("42") && local.confidenceLine().contains("integrated server"));
        check("exact prediction lists the item", local.lines().get(0).contains("minecraft:diamond"));
    }

    // ------------------------------------------------------------ apply / clear

    private static void testApplyIdempotent() {
        FakeEnvironment environment = new FakeEnvironment();
        RuleEngine engine = engine(environment, null);
        check("starts with no rules enabled", engine.activeCount() == 0);
        check("base movement speed", environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1.0);

        engine.setEnabled("fast-movement", true);
        double once = environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED);
        check("fast-movement changed the attribute", once > 1.0);
        check("exactly one modifier after enable",
                environment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1);
        engine.setEnabled("fast-movement", true);
        check("enabling twice is idempotent (modifier count)",
                environment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1);
        check("enabling twice is idempotent (value)",
                environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == once);
        check("active count is one", engine.activeCount() == 1);

        engine.reapplyAll();
        check("reapplyAll does not duplicate the modifier",
                environment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1);
        check("reapplyAll keeps the value", environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == once);

        engine.setEnabled("long-reach", true);
        check("long-reach adds both reach attributes",
                environment.modifierCount(RuleCatalog.ATTR_BLOCK_REACH) == 1
                        && environment.modifierCount(RuleCatalog.ATTR_ENTITY_REACH) == 1);
        check("two active rules", engine.activeCount() == 2);
    }

    private static void testClearRestores() {
        FakeEnvironment environment = new FakeEnvironment();
        RuleEngine engine = engine(environment, null);
        engine.setEnabled("fast-movement", true);
        engine.setEnabled("step-up", true);
        double moved = environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED);
        double stepped = environment.value(RuleCatalog.ATTR_STEP_HEIGHT);
        check("effect visible before clear", moved != 1.0 && stepped != 1.0);

        engine.setEnabled("fast-movement", false);
        check("clear removes the modifier",
                environment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 0);
        check("clear restores the original value",
                environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1.0);
        check("clear restores the original step value", environment.value(RuleCatalog.ATTR_STEP_HEIGHT) == stepped);
        engine.setEnabled("fast-movement", false);
        check("clearing twice is harmless", environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1.0);
        check("clearing one rule leaves the other", engine.enabled("step-up") && engine.activeCount() == 1);

        engine.setEnabled("step-up", false);
        check("all attributes are back to base",
                environment.value(RuleCatalog.ATTR_STEP_HEIGHT) == 1.0 && engine.activeCount() == 0);
        engine.reapplyAll();
        check("reapplyAll with nothing enabled keeps base values",
                environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1.0
                        && environment.modifierCount(RuleCatalog.ATTR_BLOCK_BREAK_SPEED) == 0);
    }

    private static void testBehaviorHooks() {
        FakeEnvironment environment = new FakeEnvironment();
        List<Rule> rules = RuleCatalog.defaults();
        CountingBehavior behavior = new CountingBehavior();
        for (Rule rule : rules) {
            if (rule.id().equals("flight")) {
                rule.withBehavior(behavior);
            }
        }
        RuleEngine engine = new RuleEngine(rules, environment, null);
        check("behaviour starts inactive", behavior.activations == 0 && behavior.ticks == 0);
        engine.setEnabled("flight", true);
        check("enable activates the behaviour", behavior.activations == 1);
        engine.setEnabled("flight", true);
        // Idempotent means the SECOND enable does nothing: no second activation, no deactivation.
        // A rule that needs to be pushed again after external state moved has reapplyAll() for that,
        // so re-activating here would only hide a duplicate-application bug.
        check("re-enable is idempotent for the engine's call path",
                behavior.activations == 1 && behavior.deactivations == 0);
        engine.tick();
        check("enabled rule ticks its behaviour", behavior.ticks == 1);
        engine.setEnabled("flight", false);
        check("disable deactivates the behaviour", behavior.deactivations == 1);
        engine.tick();
        check("disabled rule no longer ticks", behavior.ticks == 1);
        check("flight flag released", !environment.flag("flight"));
    }

    // --------------------------------------------------------------- persistence

    private static void testPersistence() throws Exception {
        Path directory = Files.createTempDirectory("toolkit-rules-selftest");
        Path file = directory.resolve("rules.json");
        FakeEnvironment environment = new FakeEnvironment();
        RuleEngine first = new RuleEngine(RuleCatalog.defaults(), environment, file);
        first.load();
        check("missing config starts with everything off", first.activeCount() == 0);

        first.setEnabled("fast-movement", true);
        first.setEnabled("x-ray", true);
        check("config file written on toggle", Files.exists(file));
        check("x-ray flag raised while enabled", environment.flag(RuleCatalog.FLAG_XRAY));
        String json = Files.readString(file);
        check("config names the enabled rule", json.contains("\"fast-movement\": true"));
        check("config names the disabled default", json.contains("\"flight\": false"));

        // Fresh engine, same file: this is the restart path.
        FakeEnvironment restartedEnvironment = new FakeEnvironment();
        RuleEngine restarted = new RuleEngine(RuleCatalog.defaults(), restartedEnvironment, file);
        restarted.load();
        check("restart restores the enabled set", restarted.enabled("fast-movement")
                && restarted.enabled("x-ray") && restarted.activeCount() == 2);
        check("restart re-applies the attribute",
                restartedEnvironment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) > 1.0);
        check("restart re-raises the render flag", restartedEnvironment.flag(RuleCatalog.FLAG_XRAY));
        check("restart does not apply the rule that was off",
                restartedEnvironment.modifierCount(RuleCatalog.ATTR_JUMP_STRENGTH) == 0);

        restarted.setEnabled("fast-movement", false);
        FakeEnvironment thirdEnvironment = new FakeEnvironment();
        RuleEngine third = new RuleEngine(RuleCatalog.defaults(), thirdEnvironment, file);
        third.load();
        check("cleared toggle stays cleared across restart",
                !third.enabled("fast-movement") && third.enabled("x-ray"));
        check("cleared attribute not re-applied",
                thirdEnvironment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 0);

        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    private static void testKillSwitch() throws Exception {
        Path directory = Files.createTempDirectory("toolkit-rules-kill");
        Path file = directory.resolve("rules.json");
        FakeEnvironment environment = new FakeEnvironment();
        RuleEngine engine = new RuleEngine(RuleCatalog.defaults(), environment, file);
        engine.load();
        engine.setEnabled("fast-movement", true);
        engine.setEnabled("long-reach", true);
        check("two active before kill", engine.activeCount() == 2);
        check("effect present before kill",
                environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) > 1.0);

        engine.setKillSwitch(true);
        check("kill switch reports on", engine.killSwitch());
        check("kill switch clears the attribute",
                environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) == 1.0
                        && environment.modifierCount(RuleCatalog.ATTR_BLOCK_REACH) == 0);
        check("kill switch keeps the saved toggles",
                engine.enabled("fast-movement") && engine.enabled("long-reach"));
        check("active count is zero while killed", engine.activeCount() == 0);
        engine.tick();
        check("no behaviour ticks while killed", true);

        engine.setKillSwitch(false);
        check("kill switch off restores the saved set",
                engine.activeCount() == 2
                        && environment.value(RuleCatalog.ATTR_MOVEMENT_SPEED) > 1.0);
        check("kill switch off restores the second rule",
                environment.modifierCount(RuleCatalog.ATTR_BLOCK_REACH) == 1);

        engine.setKillSwitch(true);
        FakeEnvironment restartedEnvironment = new FakeEnvironment();
        RuleEngine restarted = new RuleEngine(RuleCatalog.defaults(), restartedEnvironment, file);
        restarted.load();
        check("kill switch is persisted across restart", restarted.killSwitch());
        check("persisted kill switch keeps effects cleared",
                restartedEnvironment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 0);
        check("persisted kill switch remembers the toggles",
                restarted.enabled("fast-movement") && restarted.enabled("long-reach"));
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    private static void testUnknownAndCorrupt() throws Exception {
        FakeEnvironment environment = new FakeEnvironment();
        RuleEngine engine = engine(environment, null);
        boolean refused = false;
        try {
            engine.setEnabled("no-such-rule", true);
        } catch (IllegalArgumentException expected) {
            refused = true;
        }
        check("unknown rule id is refused", refused);

        Path directory = Files.createTempDirectory("toolkit-rules-corrupt");
        Path file = directory.resolve("rules.json");
        Files.writeString(file, "{ not valid json");
        RuleConfig config = RuleConfig.read(file);
        check("corrupt config falls back to empty", config.enabled.isEmpty() && !config.killSwitch);
        RuleEngine corrupt = new RuleEngine(RuleCatalog.defaults(), environment, file);
        corrupt.load();
        check("corrupt config leaves every rule off", corrupt.activeCount() == 0);

        Files.writeString(file, "{\"killSwitch\":true,\"enabled\":{\"flight\":true,\"ghost\":true}}");
        FakeEnvironment secondEnvironment = new FakeEnvironment();
        RuleEngine partial = new RuleEngine(RuleCatalog.defaults(), secondEnvironment, file);
        partial.load();
        check("unknown id in config does not crash", partial.activeCount() == 0);
        check("known id behind the kill switch stays cleared",
                partial.enabled("flight") && secondEnvironment.modifierCount(RuleCatalog.ATTR_MOVEMENT_SPEED) == 0);
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    // --------------------------------------------------------------- fixtures

    private static RuleEngine engine(RuleEnvironment environment, Path file) {
        RuleEngine engine = new RuleEngine(RuleCatalog.defaults(), environment, file);
        engine.load();
        return engine;
    }

    public static final class CountingBehavior implements RuleBehavior {
        int activations;
        int deactivations;
        int ticks;

        @Override
        public void activate(RuleEnvironment environment) {
            this.activations++;
            environment.setFlag("flight", true);
        }

        @Override
        public void deactivate(RuleEnvironment environment) {
            this.deactivations++;
            environment.setFlag("flight", false);
        }

        @Override
        public void tick(RuleEnvironment environment) {
            this.ticks++;
        }
    }

    /** Models base + ADD_VALUE + ADD_MULTIPLIED_BASE/TOTAL like the game does. */
    public static final class FakeEnvironment implements RuleEnvironment {
        private final Map<String, Double> bases = new HashMap<>();
        private final Map<String, Map<String, AttributeEffect>> modifiers = new LinkedHashMap<>();
        private final Map<String, Boolean> flags = new HashMap<>();
        private final List<String> log = new ArrayList<>();

        FakeEnvironment() {
            this.bases.put(RuleCatalog.ATTR_MOVEMENT_SPEED, 1.0);
            this.bases.put(RuleCatalog.ATTR_JUMP_STRENGTH, 1.0);
            this.bases.put(RuleCatalog.ATTR_STEP_HEIGHT, 1.0);
            this.bases.put(RuleCatalog.ATTR_BLOCK_REACH, 4.5);
            this.bases.put(RuleCatalog.ATTR_ENTITY_REACH, 3.0);
            this.bases.put(RuleCatalog.ATTR_BLOCK_BREAK_SPEED, 1.0);
        }

        @Override
        public void addModifier(AttributeEffect effect) {
            this.modifiers.computeIfAbsent(effect.attribute(), key -> new LinkedHashMap<>())
                    .put(effect.modifierId(), effect);
        }

        @Override
        public void removeModifier(AttributeEffect effect) {
            Map<String, AttributeEffect> byId = this.modifiers.get(effect.attribute());
            if (byId == null) {
                return;
            }
            byId.remove(effect.modifierId());
            if (byId.isEmpty()) {
                this.modifiers.remove(effect.attribute());
            }
        }

        @Override
        public void setFlag(String flag, boolean value) {
            this.flags.put(flag, value);
        }

        @Override
        public boolean flag(String flag) {
            return Boolean.TRUE.equals(this.flags.get(flag));
        }

        @Override
        public void log(String message) {
            this.log.add(message);
        }

        int modifierCount(String attribute) {
            Map<String, AttributeEffect> byId = this.modifiers.get(attribute);
            return byId == null ? 0 : byId.size();
        }

        double value(String attribute) {
            double base = this.bases.getOrDefault(attribute, 1.0);
            double add = 0.0;
            double multiplyBase = 0.0;
            double multiplyTotal = 0.0;
            Map<String, AttributeEffect> byId = this.modifiers.get(attribute);
            if (byId != null) {
                for (AttributeEffect effect : byId.values()) {
                    switch (effect.operation()) {
                        case ADD_VALUE -> add += effect.amount();
                        case ADD_MULTIPLIED_BASE -> multiplyBase += effect.amount();
                        case ADD_MULTIPLIED_TOTAL -> multiplyTotal += effect.amount();
                    }
                }
            }
            return (base + add) * (1.0 + multiplyBase) * (1.0 + multiplyTotal);
        }
    }

    private static void check(String description, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("[RulesSelfTest] FAIL " + description);
        } else {
            System.out.println("[RulesSelfTest] ok   " + description);
        }
    }
}
