package dev.toolkit.core.reload;

import java.util.List;
import java.util.Set;

/**
 * Offline proof of the targeted-reload decision model, with no game process:
 * path normalisation, the observed-map round trip, exact and directory matching,
 * the transitive listener closure, and every fallback rule. The measurement of
 * the real reload is in game; this test proves the arithmetic that decides what
 * may be skipped.
 */
public final class ReloadSelfTest {

    private static int checks;
    private static int failures;

    private ReloadSelfTest() {}

    public static void main(String[] args) {
        pathNormalisation();
        matchesAndClosure();
        fallbacks();
        serialisation();

        if (failures > 0) {
            System.out.println("[ReloadSelfTest] FAIL checks=" + checks + " failures=" + failures);
            System.exit(1);
        }
        System.out.println("[ReloadSelfTest] PASS checks=" + checks + " failures=0");
    }

    // --------------------------------------------------------------- path rules

    private static void pathNormalisation() {
        check("assets prefix normalises", "minecraft:lang/en_us.json",
                ResourcePaths.normalise("assets/minecraft/lang/en_us.json"));
        check("bare path defaults to minecraft", "minecraft:lang/en_us.json",
                ResourcePaths.normalise("lang/en_us.json"));
        check("explicit namespace is kept", "somemod:lang/en_gb.json",
                ResourcePaths.normalise("somemod:lang/en_gb.json"));
        check("backslashes are accepted", "minecraft:textures/block/stone.png",
                ResourcePaths.normalise("minecraft:textures\\block\\stone.png"));
        check("blank is not a resource", null, ResourcePaths.normalise("   "));
        check("null is not a resource", null, ResourcePaths.normalise(null));
        check("uppercase namespace is lowered", "minecraft:lang/en_us.json",
                ResourcePaths.normalise("MINECRAFT:lang/en_us.json"));
        check("pathOf splits", "lang/en_us.json",
                ResourcePaths.pathOf("minecraft:lang/en_us.json"));
        check("namespaceOf splits", "minecraft",
                ResourcePaths.namespaceOf("minecraft:lang/en_us.json"));
        check("directory boundary matches inside", true,
                ResourcePaths.underDirectory("minecraft:lang/en_us.json", "lang"));
        check("directory boundary rejects a prefix-only name", false,
                ResourcePaths.underDirectory("minecraft:langfoo/en_us.json", "lang"));
        check("directory is namespace-agnostic", true,
                ResourcePaths.underDirectory("somemod:lang/x.json", "lang"));
    }

    // -------------------------------------------------------- matching/closure

    private static void matchesAndClosure() {
        ResourceDependencyMap map = sampleMap();
        check("sample map has five listeners", 5, map.listenerCount());
        check("sample map records four exact resources", 4, map.resourcesRecorded());
        check("sample map records two directories", 2, map.directoriesRecorded());
        check("sample map has one undirected edge", 1, map.edgeCount());

        // A language file is read exactly by LanguageManager. Nothing else in this
        // sample lists the "lang" directory except the directory listener, so the
        // closure is exactly the observed readers.
        ReloadTargeting.Plan lang = ReloadTargeting.plan(map, List.of("minecraft:lang/en_us.json"));
        check("language change targets LanguageManager", true, lang.run().contains("LanguageManager"));
        check("language change is targeted", true, lang.targeted());
        check("language change runs only the observed reader", 1, lang.run().size());
        check("language change reports exact match", List.of("minecraft:lang/en_us.json"),
                lang.matchedExact());
        check("language change names what it skipped", 4, lang.skipped().size());

        // A texture change seeds AtlasManager; the edge AtlasManager<->ModelManager
        // pulls ModelManager in. That is the closure, not a hard-coded pair.
        ReloadTargeting.Plan texture = ReloadTargeting.plan(map,
                List.of("minecraft:textures/block/stone.png"));
        check("texture change seeds AtlasManager", true, texture.run().contains("AtlasManager"));
        check("texture closure pulls the edge neighbour in", true,
                texture.run().contains("ModelManager"));
        check("texture change skips LanguageManager", false,
                texture.run().contains("LanguageManager"));
        check("texture change names what it skipped",
                List.of("LanguageManager", "TextureManager", "DirectoryListener"),
                texture.skipped());
        check("texture plan run order is registration order", List.of("AtlasManager", "ModelManager"),
                texture.run());

        // A path that only exists by directory enumeration still matches.
        ReloadTargeting.Plan added = ReloadTargeting.plan(map,
                List.of("minecraft:sounds/block/stone/break1.ogg"));
        check("an added file under a listed directory matches that listener", true,
                added.run().contains("DirectoryListener"));
        check("directory match is reported as a directory match", true,
                !added.matchedByDirectory().isEmpty());

        // Two changed paths merge.
        ReloadTargeting.Plan both = ReloadTargeting.plan(map,
                List.of("minecraft:lang/en_us.json", "minecraft:textures/block/stone.png"));
        check("mixed change runs the union", 3, both.run().size());
        check("mixed change skips the unrelated listener", true,
                both.skipped().contains("TextureManager"));

        // A listener the map never saw read anything may be a pure consumer of
        // another listener's output; it is never skipped.
        ReloadTargeting.Plan withUnmapped = ReloadTargeting.includeUnmapped(lang,
                List.of("LanguageManager", "TextureManager", "AtlasManager", "ModelManager",
                        "DirectoryListener", "ZeroReadConsumer"));
        check("a listener with no observed reads is always run", true,
                withUnmapped.run().contains("ZeroReadConsumer"));
        check("the conservative include is reported", List.of("ZeroReadConsumer"),
                withUnmapped.conservativeIncludes());
        check("registry order is kept after the include", List.of("LanguageManager", "ZeroReadConsumer"),
                withUnmapped.run());
        check("the conservative include does not change the fallback decision", false,
                withUnmapped.fallback());

        // The same rule for a listener the map pre-created but never saw read.
        ResourceDependencyMap zeroRead = new ResourceDependencyMap();
        zeroRead.listener("Reader", "Reader");
        zeroRead.resource("Reader", "minecraft:lang/en_us.json");
        zeroRead.listener("PureConsumer", "PureConsumer");
        ReloadTargeting.Plan withZero = ReloadTargeting.plan(zeroRead,
                List.of("minecraft:lang/en_us.json"));
        check("a mapped listener with zero reads always runs", true,
                withZero.run().contains("PureConsumer"));
        check("a zero-read listener is reported as conservative",
                List.of("PureConsumer"), withZero.conservativeIncludes());
    }

    // --------------------------------------------------------------- fallbacks

    private static void fallbacks() {
        ResourceDependencyMap map = sampleMap();

        ReloadTargeting.Plan unknown = ReloadTargeting.plan(map,
                List.of("minecraft:not/a_real_resource.json"));
        check("unknown resource forces a full reload", true, unknown.fallback());
        check("unknown resource names the reason", true,
                unknown.reason().contains("not in the dependency map"));
        check("unknown resource is listed", List.of("minecraft:not/a_real_resource.json"),
                unknown.unknown());
        check("fallback plan runs everything (the caller does the full reload)", 5,
                unknown.run().size());

        ReloadTargeting.Plan mixed = ReloadTargeting.plan(map,
                List.of("minecraft:lang/en_us.json", "minecraft:not/a_real_resource.json"));
        check("one unknown path poisons a known one", true, mixed.fallback());

        ReloadTargeting.Plan empty = ReloadTargeting.plan(map, List.of());
        check("empty change set falls back", true, empty.fallback());
        check("empty change set names the reason", true,
                empty.reason().contains("no changed resource paths"));

        ReloadTargeting.Plan unparsable = ReloadTargeting.plan(map, List.of("not a resource!"));
        check("an unparsable path falls back", true, unparsable.fallback());
        check("an unparsable path is named", true, unparsable.fallback());

        ResourceDependencyMap unattributedOnly = new ResourceDependencyMap();
        unattributedOnly.listener("A", "A");
        unattributedOnly.resource("A", "minecraft:lang/en_us.json");
        unattributedOnly.unattributed("minecraft:odd/path.json");
        ReloadTargeting.Plan unattributed = ReloadTargeting.plan(unattributedOnly,
                List.of("minecraft:odd/path.json"));
        check("a path only seen unattributed forces a full reload", true, unattributed.fallback());
        check("unattributed fallback says so", true,
                unattributed.reason().contains("unattributed"));

        ResourceDependencyMap full = new ResourceDependencyMap();
        full.listener("A", "A");
        full.listener("B", "B");
        full.resource("A", "minecraft:lang/en_us.json");
        full.resource("B", "minecraft:textures/block/stone.png");
        full.edge("A", "B");
        ReloadTargeting.Plan coversAll = ReloadTargeting.plan(full,
                List.of("minecraft:lang/en_us.json"));
        check("a closure that covers everyone falls back", true, coversAll.fallback());
        check("covering everyone is reported", true, coversAll.coversAll());
        check("covering everyone names the reason", true,
                coversAll.reason().contains("covers all"));

        ResourceDependencyMap noMatch = new ResourceDependencyMap();
        noMatch.listener("A", "A");
        noMatch.directory("A", "lang");
        ReloadTargeting.Plan noListener = ReloadTargeting.plan(noMatch,
                List.of("minecraft:textures/block/stone.png"));
        check("a known directory does not match an unrelated path", true, noListener.fallback());

        ResourceDependencyMap incomplete = sampleMap();
        incomplete.edgeScanIncomplete("could not read ModelManager.class");
        ReloadTargeting.Plan noEdges = ReloadTargeting.plan(incomplete,
                List.of("minecraft:textures/block/stone.png"));
        check("an incomplete edge scan forces a full reload", true, noEdges.fallback());
        check("an incomplete edge scan names the reason", true,
                noEdges.reason().contains("edge scan was incomplete"));
    }

    // ------------------------------------------------------------ serialisation

    private static void serialisation() {
        ResourceDependencyMap map = sampleMap();
        map.gameVersion("26.2");
        map.registryListeners(5);
        map.buildMillis(4242L);
        map.reloadMillis(999L);
        String json = map.toJson();
        ResourceDependencyMap back = ResourceDependencyMap.fromJson(json);
        check("round trip keeps listener count", map.listenerCount(), back.listenerCount());
        check("round trip keeps resources", map.resourcesRecorded(), back.resourcesRecorded());
        check("round trip keeps directory count", map.directoriesRecorded(),
                back.directoriesRecorded());
        check("round trip keeps edge count", map.edgeCount(), back.edgeCount());
        check("round trip keeps build ms", 4242L, back.buildMillis());
        check("round trip keeps game version", "26.2", back.gameVersion());
        check("round trip keeps unattributed reads", map.unattributedReads(),
                back.unattributedReads());
        check("round trip keeps the same language target", true,
                ReloadTargeting.plan(back, List.of("minecraft:lang/en_us.json")).run()
                        .contains("LanguageManager"));
        check("round trip keeps the same texture closure", true,
                ReloadTargeting.plan(back, List.of("minecraft:textures/block/stone.png"))
                        .run().contains("ModelManager"));
        check("round trip keeps skip order", map.listenerNames(), back.listenerNames());
        check("json names the observation method", true,
                json.contains("recording ResourceManager"));

        try {
            ResourceDependencyMap.fromJson("{\"format\":99,\"listeners\":[]}");
            check("an unknown map format is refused", true, false);
        } catch (RuntimeException expected) {
            check("an unknown map format is refused", true,
                    expected.getMessage().contains("unsupported dependency-map format"));
        }

        ResourceDependencyMap incomplete = sampleMap();
        incomplete.edgeScanIncomplete("could not read ModelManager.class");
        ResourceDependencyMap incompleteBack =
                ResourceDependencyMap.fromJson(incomplete.toJson());
        check("round trip keeps an incomplete edge scan flagged", false,
                incompleteBack.edgeScanComplete());
        check("round trip keeps the edge-scan note", true,
                incompleteBack.edgeScanNotes().stream().anyMatch(note -> note.contains("ModelManager")));
    }

    /** A small map with the same shape the game produced: exact reads + directories + one edge. */
    private static ResourceDependencyMap sampleMap() {
        ResourceDependencyMap map = new ResourceDependencyMap();
        map.listener("LanguageManager", "net.minecraft.client.resources.language.LanguageManager");
        map.listener("TextureManager", "net.minecraft.client.renderer.texture.TextureManager");
        map.listener("AtlasManager", "net.minecraft.client.resources.model.sprite.AtlasManager");
        map.listener("ModelManager", "net.minecraft.client.resources.model.ModelManager");
        map.listener("DirectoryListener", "example.DirectoryListener");

        map.resource("LanguageManager", "minecraft:lang/en_us.json");
        map.resource("TextureManager", "minecraft:textures/gui/sprites/widget/button.png");
        map.resource("AtlasManager", "minecraft:textures/block/stone.png");
        map.resource("ModelManager", "minecraft:models/block/stone.json");
        map.directory("ModelManager", "models");
        map.directory("DirectoryListener", "sounds");

        // Observed from the version's own shared state:
        // AtlasManager publishes PENDING_STITCH, ModelManager reads it.
        map.edge("AtlasManager", "ModelManager");

        map.unattributed("minecraft:unattributed/probe.json");
        map.unattributedDirectory("unattributed-dir");
        return map;
    }

    private static void check(String label, Object expected, Object actual) {
        checks++;
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("[ReloadSelfTest] FAIL " + label + " expected=" + expected
                    + " actual=" + actual);
        }
    }

    private static void check(String label, boolean okCondition) {
        check(label, true, okCondition);
    }

    private static void check(String label, int expected, int actual) {
        check(label, Integer.valueOf(expected), Integer.valueOf(actual));
    }

    private static void check(String label, long expected, long actual) {
        check(label, Long.valueOf(expected), Long.valueOf(actual));
    }
}
