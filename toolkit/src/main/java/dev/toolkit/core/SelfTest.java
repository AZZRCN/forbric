package dev.toolkit.core;

import dev.toolkit.core.provenance.FieldReferences;
import dev.toolkit.core.provenance.ImpactModel;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Offline proof of the object-graph core. Runs with no Minecraft classes and no
 * game process: {@code gradlew selfTest}.
 *
 * <p>It is deliberately a {@code main} rather than a JUnit class so the same
 * thing can be run directly from the built classes on any JDK 25.
 */
public final class SelfTest {

    private static int checks;
    private static int failures;

    /** Fixture whose final fields are assigned from the constructor, like game state. */
    public static final class Fixture {
        private final float destroySpeed;
        private final int count;
        private String name;
        private Mode mode;
        private final List<Object> values = new ArrayList<>();
        private final Map<String, Object> named = new HashMap<>();
        private Fixture self;

        public Fixture(float destroySpeed, int count, String name) {
            this.destroySpeed = destroySpeed;
            this.count = count;
            this.name = name;
            this.mode = Mode.ALPHA;
            this.values.add("first");
            this.values.add(2.5f);
            this.named.put("hardness", destroySpeed);
            this.self = this;
        }
    }

    public enum Mode {
        ALPHA, BETA
    }

    public static void main(String[] args) throws Exception {
        System.out.println("[SelfTest] JDK " + System.getProperty("java.version")
                + " unsafeAvailable=" + ReflectAccess.unsafeAvailable());

        testVarHandleFact();
        testFinalWrite();
        testGraphAndGuards();
        testSearchIndex();
        testPatchRoundTrip();
        testMapPatch();
        testRecordPatch();
        testDepthGuard();
        testUuidValues();
        testInvocation();
        testPatchHooks();
        testIdentityRepair();
        testFieldReferences();
        testImpactModel();
        // The region-snapshot format and rails are a separate main so they also
        // run standalone; invoked here so the one offline gate covers them too.
        dev.toolkit.core.snapshot.SnapshotSelfTest.run();
        // The item workshop's pure model: SNBT, edit validation, the synthetic
        // stack round trip, preset files and slot bounds. No Minecraft class.
        dev.toolkit.core.item.ItemWorkshopSelfTest.run();
        checks += dev.toolkit.core.item.ItemWorkshopSelfTest.checkCount();
        failures += dev.toolkit.core.item.ItemWorkshopSelfTest.failureCount();
        // Method surgery: profile version/rails, exact matching, the synthetic
        // noop/constant/throw rewrite (called for real in a scratch loader), the
        // offline class-processor path and the service registration.
        int[] surgery = dev.toolkit.core.surgery.SurgerySelfTest.run();
        checks += surgery[0];
        failures += surgery[1];

        System.out.println("[SelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) {
            throw new AssertionError(failures + " self-test check(s) failed");
        }
    }

    private static void testVarHandleFact() throws Exception {
        Field field = Fixture.class.getDeclaredField("destroySpeed");
        VarHandle handle = MethodHandles.privateLookupIn(Fixture.class, MethodHandles.lookup())
                .unreflectVarHandle(field);
        boolean writable = handle.isAccessModeSupported(VarHandle.AccessMode.SET);
        System.out.println("[SelfTest] VarHandle SET on final field supported=" + writable
                + " (expected false; this is why final writes use Unsafe)");
        check("VarHandle reports final field read-only", !writable);
        boolean threw = false;
        try {
            handle.set(new Fixture(0.8f, 1, "x"), 2.0f);
        } catch (UnsupportedOperationException expected) {
            threw = true;
        }
        check("VarHandle.set on final field throws UnsupportedOperationException", threw);
    }

    private static void testFinalWrite() throws Exception {
        Fixture fixture = new Fixture(0.8f, 7, "before");
        Field speed = Fixture.class.getDeclaredField("destroySpeed");
        ReflectAccess.Slot slot = ReflectAccess.slot(speed);
        System.out.println("[SelfTest] final field write mechanism=" + slot.writeMechanism()
                + " isFinal=" + slot.isFinal());
        check("final field chooses Unsafe", slot.writeMechanism().equals("Unsafe"));
        Object after = slot.set(fixture, 0.15f);
        check("final float read-back", ((Float) after) == 0.15f);
        check("final float changed (reflective read)", readFloat(fixture) == 0.15f);

        Field name = Fixture.class.getDeclaredField("name");
        ReflectAccess.write(fixture, name, "after");
        check("mutable String write", "after".equals(fixture.name));

        Field mode = Fixture.class.getDeclaredField("mode");
        ReflectAccess.write(fixture, mode, Mode.BETA);
        check("enum write", fixture.mode == Mode.BETA);

        check("parse float suffix", Values.parse("0.25f", float.class).equals(0.25f));
        check("parse boolean", Values.parse("true", boolean.class).equals(Boolean.TRUE));
        check("parse enum", Values.parse("BETA", Mode.class) == Mode.BETA);
    }

    private static void testGraphAndGuards() throws Exception {
        Fixture fixture = new Fixture(0.8f, 3, "graph");
        GraphWalker walker = new GraphWalker(6, 100, 5000, 120, false);
        GraphNode root = walker.root(fixture);
        GraphNode speed = child(root, "destroySpeed");
        check("graph exposes final field", speed != null && speed.editable());
        check("graph path is a field path", speed != null && speed.path().equals("destroySpeed"));
        check("graph read value", speed != null && ((Float) speed.value()) == 0.8f);

        GraphNode.WriteOutcome outcome = speed.write("0.15");
        check("graph write succeeds", outcome.ok());
        check("graph write changed field", readFloat(fixture) == 0.15f);
        System.out.println("[SelfTest] graph write: " + outcome.message());

        GraphNode list = child(root, "values");
        check("list node expands", list != null && list.children().size() == 2);
        check("list index path", list.children().get(1).path().equals("values[1]"));
        GraphNode.WriteOutcome listWrite = list.children().get(0).write("changed");
        check("list element write", listWrite.ok() && "changed".equals(fixture.values.get(0)));

        GraphNode map = child(root, "named");
        check("map node expands", map != null && map.children().size() == 1);
        check("map key path", map.children().get(0).path().contains("['hardness']"));

        GraphNode self = child(root, "self");
        check("cycle node is present but empty", self != null && self.children().isEmpty());
        check("walker node budget", walker.nodeCount() > 0);
    }

    private static void testSearchIndex() {
        ClassIndex.BuildResult result = ClassIndex.build(
                SelfTest.class.getClassLoader(),
                List.of("dev.toolkit.core"),
                List.of(Fixture.class),
                List.of());
        System.out.println("[SelfTest] index classes=" + result.classCount()
                + " fields=" + result.fieldCount()
                + " loadFailures=" + result.loadFailures()
                + " sources=" + result.sources());
        check("index found classes", result.classCount() > 0);
        List<ClassIndex.FieldHit> byName = result.index().byNameContains("destroySpeed", 50);
        check("search by name finds destroySpeed",
                byName.stream().anyMatch(h -> h.className().endsWith("SelfTest$Fixture")));
        List<ClassIndex.FieldHit> floats = result.index().byType("float", 500);
        check("search by type float finds it",
                floats.stream().anyMatch(h -> h.fieldName().equals("destroySpeed")));
        check("index marks final", byName.stream()
                .filter(h -> h.fieldName().equals("destroySpeed"))
                .anyMatch(ClassIndex.FieldHit::isFinal));
    }

    private static void testPatchRoundTrip() throws Exception {
        Fixture fixture = new Fixture(0.8f, 1, "patch");
        GraphNode speed = child(new GraphWalker().root(fixture), "destroySpeed");
        PatchRecord record = PatchRecord.of("fixture", "test", speed.segments(), speed.path(),
                speed.editType(), 0.15f, "Unsafe");
        Path directory = Files.createTempDirectory("toolkit-selftest");
        Path file = directory.resolve("patches.json");
        PatchFile.of(List.of(record)).write(file);

        PatchFile loaded = PatchFile.read(file);
        check("patch file round-trips one record", loaded.patches.size() == 1);
        Fixture fresh = new Fixture(0.8f, 1, "fresh");
        Patcher.ApplyResult applied = Patcher.apply(fresh, loaded.patches.get(0));
        System.out.println("[SelfTest] patch apply: " + applied.message());
        check("patch applies to a fresh object", applied.ok());
        check("patch changed the fresh field", readFloat(fresh) == 0.15f);
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);
    }

    private static void testRecordPatch() {
        // 26.2's level difficulty is a component of a record, which both VarHandle
        // and Unsafe refuse. The writer must rebuild the record chain instead.
        RecordHolder holder = new RecordHolder(new Outer(new Inner(1, "a"), "o"));
        PatchRecord record = PatchRecord.of("record", "test",
                List.of(Segment.field("outer"), Segment.field("inner"), Segment.field("value")),
                "outer.inner.value", int.class, 42, "generic-graph");
        Patcher.ApplyResult applied = Patcher.apply(holder, record);
        System.out.println("[SelfTest] record patch: " + applied.message()
                + " mechanism=" + applied.mechanism());
        check("record-component patch applies", applied.ok());
        check("record-component patch changed the nested value",
                holder.outer.inner.value == 42);
        check("record-component patch keeps the other component",
                "a".equals(holder.outer.inner.label) && "o".equals(holder.outer.name));
        check("record-component patch reports the record rebuild mechanism",
                "record rebuild".equals(applied.mechanism()));
    }

    private static void testMapPatch() throws Exception {
        Fixture fixture = new Fixture(0.8f, 1, "map");
        GraphNode map = child(new GraphWalker().root(fixture), "named");
        GraphNode entry = map.children().get(0);
        PatchRecord record = PatchRecord.of("fixture", "test", entry.segments(), entry.path(),
                entry.editType(), 0.5f, "container");
        Patcher.ApplyResult applied = Patcher.apply(fixture, record);
        check("map patch applies", applied.ok() && ((Float) fixture.named.get("hardness")) == 0.5f);
    }

    private static void testDepthGuard() {
        Chain head = new Chain();
        Chain cursor = head;
        for (int i = 0; i < 30; i++) {
            cursor.next = new Chain();
            cursor = cursor.next;
        }
        GraphWalker shallow = new GraphWalker(2, 10, 100, 40, false);
        GraphNode root = shallow.root(head);
        GraphNode level1 = child(root, "next");
        GraphNode level2 = level1 == null ? null : child(level1, "next");
        check("depth guard stops expansion", level2 != null && level2.children().isEmpty());
    }

    public static final class Chain {
        public Chain next;
    }

    // ------------------------------------------------------- record components

    public record Inner(int value, String label) {}

    public record Outer(Inner inner, String name) {}

    /** A mutable owner for a nested record chain, like ServerLevel -> settings. */
    public static final class RecordHolder {
        public Outer outer;

        RecordHolder(Outer outer) {
            this.outer = outer;
        }
    }

    // ------------------------------------------------------------------ spike 2

    /** An entity-like object with its own id and the cached string form the game keeps. */
    public static final class IdentityEntity {
        private UUID uuid;
        private String stringUUID;
        private final List<Object> passengers = new ArrayList<>();

        IdentityEntity(UUID uuid) {
            this.uuid = uuid;
            this.stringUUID = uuid.toString();
        }
    }

    /** The level's UUID index, modelled on the real {@code EntityLookup} shape. */
    public static final class IdentityLookup {
        private final Map<UUID, Object> byUuid = new HashMap<>();
        private final Map<Integer, Object> byId = new HashMap<>();
    }

    /** A manager holding the index plus a set of known ids and an unrelated map. */
    public static final class IdentityManager {
        private final Set<UUID> knownUuids = new java.util.HashSet<>();
        private final IdentityLookup visibleEntityStorage = new IdentityLookup();
        private final Map<UUID, Object> unrelatedIndex = new HashMap<>();
    }

    /** A UUID set with no relation to the repaired index: must not be touched. */
    public static final class Outsider {
        private final Set<UUID> ids = new java.util.HashSet<>();
    }

    public static final class WorldRoot {
        private final IdentityManager manager;
        private final IdentityLookup clientLookup;
        private final Outsider outsider;

        WorldRoot(IdentityManager manager, IdentityLookup clientLookup, Outsider outsider) {
            this.manager = manager;
            this.clientLookup = clientLookup;
            this.outsider = outsider;
        }
    }

    public static final class HookPlayer {
        public final int amount;

        HookPlayer(int amount) {
            this.amount = amount;
        }
    }

    public static final class PricedFixture {
        private int specialPriceDiff;
        private int derivedCalls;

        private void reset() {
            this.specialPriceDiff = 0;
        }

        private void derive(HookPlayer player) {
            this.derivedCalls++;
            this.specialPriceDiff = player.amount;
        }
    }

    private static void testUuidValues() {
        UUID id = UUID.nameUUIDFromBytes("self-test".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        check("UUID is an editable type", Values.isEditableType(UUID.class));
        check("UUID parses from its canonical text", id.equals(Values.parse(id.toString(), UUID.class)));
        try {
            Values.parse("not-a-uuid", UUID.class);
            check("UUID parser rejects garbage", false);
        } catch (RuntimeException expected) {
            check("UUID parser rejects garbage", true);
        }
    }

    private static void testInvocation() {
        PricedFixture fixture = new PricedFixture();
        Invocation.Result zeroArg = Invocation.invokeByName(fixture, "reset", List.of());
        check("invoke finds a private zero-arg method", zeroArg.ok());
        Invocation.Result withArg = Invocation.invokeByName(fixture, "derive",
                List.of("unrelated", new HookPlayer(21)));
        check("invoke binds a parameter from the live context", withArg.ok()
                && fixture.derivedCalls == 1 && fixture.specialPriceDiff == 21);
        System.out.println("[SelfTest] invoke signature: " + withArg.signature());
        Invocation.Result missing = Invocation.invokeByName(fixture, "noSuchHook", List.of());
        check("invoke fails a name the object does not have", !missing.ok());
        Invocation.Result unbindable = Invocation.invokeByName(fixture, "derive", List.of());
        check("invoke fails when no argument can be bound", !unbindable.ok());
    }

    private static void testPatchHooks() throws Exception {
        PricedFixture fixture = new PricedFixture();
        PatchRecord record = PatchRecord.of("priced", "test",
                List.of(Segment.field("specialPriceDiff")), "specialPriceDiff",
                int.class, 7, "VarHandle");
        record.addAfterApply("reset");
        record.addAfterApply("derive");
        Path directory = Files.createTempDirectory("toolkit-selftest-hooks");
        Path file = directory.resolve("patches.json");
        PatchFile.of(List.of(record)).write(file);
        PatchFile loaded = PatchFile.read(file);
        check("patch file keeps afterApply hooks", loaded.patches.get(0).afterApply.size() == 2);
        Patcher.ApplyResult applied = Patcher.apply(fixture, loaded.patches.get(0),
                List.of(new HookPlayer(5)));
        System.out.println("[SelfTest] hook patch: " + applied.message());
        check("patch applies its value", applied.ok() && fixture.specialPriceDiff == 5);
        check("patch ran the invalidation hooks", fixture.derivedCalls == 1);
        Files.deleteIfExists(file);
        Files.deleteIfExists(directory);

        PatchRecord broken = PatchRecord.of("priced", "test",
                List.of(Segment.field("specialPriceDiff")), "specialPriceDiff",
                int.class, 9, "VarHandle");
        broken.addAfterApply("noSuchHook");
        Patcher.ApplyResult failed = Patcher.apply(fixture, broken, List.of());
        check("patch with a failing hook is reported as failed", !failed.ok());
    }

    private static void testIdentityRepair() {
        UUID oldId = UUID.randomUUID();
        UUID newId = UUID.randomUUID();
        IdentityEntity entity = new IdentityEntity(oldId);
        IdentityEntity mirror = new IdentityEntity(oldId);
        IdentityManager manager = new IdentityManager();
        manager.visibleEntityStorage.byUuid.put(oldId, entity);
        manager.visibleEntityStorage.byId.put(7, entity);
        manager.knownUuids.add(oldId);
        manager.unrelatedIndex.put(oldId, "not the entity");
        IdentityLookup clientLookup = new IdentityLookup();
        clientLookup.byUuid.put(oldId, mirror);
        Outsider outsider = new Outsider();
        outsider.ids.add(oldId);
        WorldRoot root = new WorldRoot(manager, clientLookup, outsider);

        IdentityRepair.Plan plan = IdentityRepair.plan(List.of(entity, mirror), oldId, newId,
                List.of(root), IdentityRepair.Limits.defaults());
        System.out.println("[SelfTest] identity plan: " + plan.summary());
        for (String action : plan.descriptions()) {
            System.out.println("[SelfTest]   plan " + action);
        }
        for (String skipped : plan.skipped()) {
            System.out.println("[SelfTest]   skip " + skipped);
        }
        check("identity plan scanned the graph", plan.scanned() > 0);
        check("identity plan did not exhaust its budget", plan.complete());
        check("identity plan repairs both id caches",
                plan.descriptions().stream().filter(d -> d.contains("stringUUID")).count() == 2);
        check("identity plan re-keys both entity lookups",
                plan.descriptions().stream().filter(d -> d.contains("#byUuid")).count() == 2);
        check("identity plan repairs the known-id set",
                plan.descriptions().stream().anyMatch(d -> d.contains("#knownUuids")));
        check("identity plan leaves an unrelated UUID map alone",
                plan.skipped().stream().anyMatch(d -> d.contains("unrelatedIndex")));
        check("identity plan leaves an unrelated UUID set alone",
                plan.skipped().stream().anyMatch(d -> d.contains("Outsider#ids")));

        IdentityRepair.ApplyResult applied = plan.apply();
        System.out.println("[SelfTest] identity apply: " + applied);
        check("identity apply succeeded", applied.ok());
        check("identity apply rewrote the entity id", newId.equals(entity.uuid)
                && newId.toString().equals(entity.stringUUID));
        check("identity apply rewrote the mirror id", newId.equals(mirror.uuid)
                && newId.toString().equals(mirror.stringUUID));
        check("identity apply re-keyed the server lookup",
                manager.visibleEntityStorage.byUuid.get(newId) == entity
                        && !manager.visibleEntityStorage.byUuid.containsKey(oldId));
        check("identity apply kept the id-indexed lookup",
                manager.visibleEntityStorage.byId.get(7) == entity);
        check("identity apply re-keyed the client lookup",
                clientLookup.byUuid.get(newId) == mirror);
        check("identity apply re-membered knownUuids",
                manager.knownUuids.contains(newId) && !manager.knownUuids.contains(oldId));
        check("identity apply left the unrelated set untouched", outsider.ids.contains(oldId));
        check("identity apply left the unrelated map untouched",
                manager.unrelatedIndex.containsKey(oldId));

        IdentityRepair.Plan tiny = IdentityRepair.plan(List.of(entity), oldId, newId,
                List.of(root), new IdentityRepair.Limits(2, 1));
        check("identity plan reports an exhausted budget", !tiny.complete());

        boolean refused = false;
        try {
            IdentityRepair.plan(List.of(entity), newId, newId, List.of(root),
                    IdentityRepair.Limits.defaults());
        } catch (IllegalArgumentException expected) {
            refused = true;
        }
        check("identity plan refuses equal old/new id", refused);
    }

    // ------------------------------------------------------------- provenance

    /** Base type whose field is accessed through the subclass in the fixture below. */
    public static class ReferenceBase {
        public int inheritedField;
    }

    public static final class ReferenceSub extends ReferenceBase {}

    /**
     * Reader-count fixture. Each field has a known number of reads, one has none,
     * one is static, one is read only by its own declaring class, and one is
     * accessed through a subclass so the constant-pool owner differs from the
     * declaring class.
     */
    public static final class ReferenceFixture {
        private int readOnce;
        private int readTwice;
        private static int staticRead;
        private int neverRead;
        private ReferenceFixture self;
        private java.util.UUID uuid;

        public int readOnceAndMore() {
            return this.readOnce;
        }

        public int readTwiceInOneMethod() {
            return this.readTwice + this.readTwice;
        }

        public static int readStatic() {
            return staticRead;
        }

        public void writeOnly() {
            this.neverRead = 1;
        }

        public int readSelf() {
            return this.self == null ? 0 : 1;
        }

        public static int readThroughSub(ReferenceSub sub) {
            return sub.inheritedField;
        }
    }

    private static void testFieldReferences() {
        ClassLoader loader = SelfTest.class.getClassLoader();
        ClassIndex.Discovery discovery = ClassIndex.discover(loader,
                List.of("dev.toolkit.core"), List.of(Fixture.class), List.of());
        long started = System.currentTimeMillis();
        FieldReferences.Index refs = FieldReferences.scan(loader, discovery.classNames(), 5000L,
                update -> { });
        System.out.println("[SelfTest] refs classes=" + refs.classCount()
                + " discovered=" + discovery.classNames().size()
                + " sources=" + discovery.sourceNames()
                + " scanned=" + refs.classesScanned()
                + " refs=" + refs.refCount()
                + " methods=" + refs.readerMethods()
                + " missing=" + refs.missingClasses()
                + " parseFailures=" + refs.parseFailures()
                + " complete=" + refs.complete()
                + " ms=" + (System.currentTimeMillis() - started));
        check("reference index scanned the fixture classes", refs.classesScanned() > 0);
        check("reference index has references", refs.refCount() > 0);
        check("reference index reports completeness", refs.complete());

        String fixture = ReferenceFixture.class.getName();
        FieldReferences.FieldReading once = refs.lookup(fixture, "readOnce", "int");
        check("known field has a known reader count range",
                once.readerSites() >= 1 && once.readerSites() < 10);
        check("self-referential read is attributed to its own class",
                once.readers().stream().anyMatch(ref -> ref.owner().equals(fixture)
                        && ref.method().equals("readOnceAndMore")));

        FieldReferences.FieldReading twice = refs.lookup(fixture, "readTwice", "int");
        check("repeated reads in one method count as sites", twice.readerSites() == 2);
        check("repeated reads de-duplicate per method", twice.distinctReaderMethods() == 1);

        FieldReferences.FieldReading staticRead = refs.lookup(fixture, "staticRead", "int");
        check("static field reader is found", staticRead.readerSites() >= 1);
        check("static reader method is named",
                staticRead.readers().stream().anyMatch(ref -> ref.method().equals("readStatic")));

        FieldReferences.FieldReading zero = refs.lookup(fixture, "neverRead", "int");
        check("field with zero readers does not crash and reports zero", zero.readerSites() == 0);
        check("field with zero readers still reports its writer", zero.writerSites() >= 1);
        check("zero-reader reading is complete", zero.complete());

        FieldReferences.FieldReading self = refs.lookup(fixture, "self", ReferenceFixture.class.getName());
        check("self-typed field reader is found", self.readerSites() >= 1);

        FieldReferences.FieldReading inherited = refs.lookup(
                ReferenceBase.class.getName(), "inheritedField", "int");
        check("field read through a subclass is attributed by assignability",
                inherited.readerSites() >= 1
                        && inherited.readers().stream()
                                .anyMatch(ref -> ref.method().equals("readThroughSub")));

        FieldReferences.FieldReading missing = refs.lookup(fixture, "noSuchField", "int");
        check("lookup of a non-existent field returns an empty reading",
                missing.readerSites() == 0 && missing.readers().isEmpty());

        check("descriptor of a primitive", "I".equals(FieldReferences.descriptorOf("int")));
        check("descriptor of a class",
                "Ljava/util/UUID;".equals(FieldReferences.descriptorOf("java.util.UUID")));
        check("descriptor of an array", "[I".equals(FieldReferences.descriptorOf("int[]")));
    }

    private static void testImpactModel() throws Exception {
        ImpactModel.FieldFacts plain = ImpactModel.FieldFacts.of(
                ReferenceFixture.class.getDeclaredField("readOnce"));
        ImpactModel.ReaderFacts readers = new ImpactModel.ReaderFacts(true, true, 3, 2, 1, "");

        ImpactModel.Report noHooks = ImpactModel.derive(plain, readers,
                ImpactModel.PersistenceFacts.none(), ImpactModel.PatchFacts.none());
        System.out.println("[SelfTest] impact (no hooks) " + noHooks.summary());
        for (ImpactModel.Line line : noHooks.lines()) {
            System.out.println("[SelfTest]   " + line.kind() + " " + line.text());
        }
        check("impact warns when no afterApply hook is known",
                noHooks.render().stream().anyMatch(text -> text.contains("no afterApply hook")));
        check("impact does not pretend a plain field is understood", noHooks.hasUnknown());
        check("impact reports readers", noHooks.render().stream()
                .anyMatch(text -> text.startsWith("readers: 3 site(s)")));

        ImpactModel.PersistenceFacts withHook = new ImpactModel.PersistenceFacts(
                "entity", true, true, "entity:ReferenceFixture",
                List.of("recompute"), null, "", List.of());
        ImpactModel.Report hooked = ImpactModel.derive(plain, readers, withHook,
                ImpactModel.PatchFacts.none());
        check("impact lists afterApply hooks as known re-derivation", hooked.render().stream()
                .anyMatch(text -> text.contains("afterApply hook(s) [recompute]")));
        check("impact lists the saved-form rebuild as known", hooked.render().stream()
                .anyMatch(text -> text.contains("write-through marks the save container dirty")));

        ImpactModel.FieldFacts uuid = ImpactModel.FieldFacts.of(
                ReferenceFixture.class.getDeclaredField("uuid"));
        ImpactModel.Report identity = ImpactModel.derive(uuid, readers,
                new ImpactModel.PersistenceFacts("entity", true, true, "entity:ReferenceFixture",
                        List.of(), null, "", List.of()),
                ImpactModel.PatchFacts.none());
        check("impact derives the entity UUID identity repair", identity.render().stream()
                .anyMatch(text -> text.contains("identity repair re-keys the cached string form")));

        ImpactModel.Report noReaders = ImpactModel.derive(plain,
                new ImpactModel.ReaderFacts(true, true, 0, 0, 0, ""),
                ImpactModel.PersistenceFacts.none(), ImpactModel.PatchFacts.none());
        check("impact labels a zero-reader field as unknown, not unused",
                noReaders.render().stream().anyMatch(text -> text.contains("readers: 0")
                        && text.contains("not counted")));

        ImpactModel.Report blockstatePatch = ImpactModel.derive(plain, readers,
                ImpactModel.PersistenceFacts.none(),
                new ImpactModel.PatchFacts("requires the mod: registry data, not saved", true, false));
        check("impact surfaces the requires-the-mod patch status",
                blockstatePatch.render().stream()
                        .anyMatch(text -> text.contains("requires the mod")));

        ImpactModel.Report unsupported = ImpactModel.derive(plain, readers,
                new ImpactModel.PersistenceFacts("custom", true, false, "",
                        List.of(), null, "", List.of()),
                ImpactModel.PatchFacts.none());
        check("impact admits an unknown saved form", unsupported.render().stream()
                .anyMatch(text -> text.contains("no serialiser probe")));

        ImpactModel.Report runtimeOnly = ImpactModel.derive(plain, readers,
                new ImpactModel.PersistenceFacts("level", true, true, "level:overworld",
                        List.of(), false, "level live-serialised", List.of()),
                new ImpactModel.PatchFacts("RUNTIME-ONLY: not in the saved form", false, true));
        check("impact repeats a runtime-only last write as a warning", runtimeOnly.render().stream()
                .anyMatch(text -> text.contains("last write: RUNTIME-ONLY")));
        check("impact counts known and unknown lines", runtimeOnly.known() > 0
                && runtimeOnly.unknown() > 0);
    }

    private static GraphNode child(GraphNode root, String field) {
        for (GraphNode candidate : root.children()) {
            if (candidate.segment() != null && field.equals(candidate.segment().field)) {
                return candidate;
            }
        }
        return null;
    }

    private static float readFloat(Fixture fixture) throws Exception {
        Field field = Fixture.class.getDeclaredField("destroySpeed");
        field.setAccessible(true);
        return field.getFloat(fixture);
    }

    private static void check(String description, boolean condition) {
        checks++;
        if (!condition) {
            failures++;
            System.out.println("[SelfTest] FAIL " + description);
        } else {
            System.out.println("[SelfTest] ok   " + description);
        }
    }
}
