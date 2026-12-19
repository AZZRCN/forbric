package dev.toolkit.core.surgery;

import dev.toolkit.client.surgery.SurgeryClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorProvider;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Offline proof of method surgery. No Minecraft class is loaded and no game
 * process is started: this is `gradlew surgerySelfTest`, and it is also called
 * from {@code SelfTest} so {@code build --offline} covers it.
 *
 * <p>It proves the parts that can be proven without a game:
 * <ul>
 *   <li>the bytecode rewrite for every mode produces a class that ASM
 *       {@code CheckClassAdapter} accepts <b>and</b> whose method, when actually
 *       invoked in a scratch class loader, returns the default / the constant /
 *       throws the chosen exception;</li>
 *   <li>matching is exact: a prefix class name or a prefix method name does not
 *       patch the near miss;</li>
 *   <li>refused targets (platform namespace, missing method, ambiguous bare name,
 *       over-cap profile) are refused with named codes and nothing is patched;</li>
 *   <li>the profile round-trips with its version, and a wrong version / bad JSON
 *       refuses the whole file;</li>
 *   <li>the service file that registers the load-time processor exists and names
 *       a class that implements the FML SPI;</li>
 *   <li>the original-byte store keeps a defensive copy.</li>
 * </ul>
 * The in-game observable effect is a separate, single launch proof.
 */
public final class SurgerySelfTest {

    private static final String FIXTURE = "toolkit/surgery/Fixture";

    private static int checks;
    private static int failures;
    private static Path temp;

    private SurgerySelfTest() {}

    public static void main(String[] args) throws Exception {
        int[] result = run();
        if (result[1] != 0) {
            throw new AssertionError(result[1] + " surgery self-test check(s) failed");
        }
    }

    /** Runs the checks and returns {@code {checks, failures}}. */
    public static int[] run() {
        checks = 0;
        failures = 0;
        try {
            temp = Files.createTempDirectory("toolkit-surgery-selftest");
            testModes();
            testTargetRefusals();
            testEntryRefusals();
            testProfileRoundTrip();
            testProfileRefusals();
            testResolver();
            testRewrites();
            testExactMatching();
            testProcessor();
            testOriginalStore();
            testServiceRegistration();
        } catch (Throwable boom) {
            failures++;
            System.out.println("[SurgerySelfTest] FAIL unexpected " + boom);
            boom.printStackTrace();
        } finally {
            if (temp != null) {
                deleteTree(temp);
            }
        }
        System.out.println("[SurgerySelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        return new int[] {checks, failures};
    }

    // ------------------------------------------------------------------ modes

    private static void testModes() {
        for (SurgeryMode mode : SurgeryMode.values()) {
            check("mode id round-trips: " + mode,
                    SurgeryMode.fromId(mode.id()) == mode);
        }
        check("mode id is noop", SurgeryMode.NOOP.id().equals("noop"));
        check("unknown mode is null", SurgeryMode.fromId("explode") == null);
        check("skip is inactive", !SurgeryMode.SKIP.active());
        check("throw is active", SurgeryMode.THROW.active());
    }

    // ---------------------------------------------------------------- targets

    private static void testTargetRefusals() {
        SurgeryTarget good = new SurgeryTarget(
                "net.minecraft.world.item.ItemStack", "getMaxStackSize", "()I");
        check("legal target accepted", good.valid());
        check("legal target key", good.key().equals(
                "net.minecraft.world.item.ItemStack#getMaxStackSize()I"));
        check("internal owner", good.internalOwner()
                .equals("net/minecraft/world/item/ItemStack"));

        expectTargetRefusal("java.lang.String", "length", "()I", SurgeryRefusal.NAMESPACE);
        expectTargetRefusal("jdk.internal.Foo", "bar", "()V", SurgeryRefusal.NAMESPACE);
        expectTargetRefusal("sun.misc.Unsafe", "foo", "()V", SurgeryRefusal.NAMESPACE);
        expectTargetRefusal("org.lwjgl.system.Memory", "foo", "()V", SurgeryRefusal.NAMESPACE);
        expectTargetRefusal("java", "foo", "()V", SurgeryRefusal.NAMESPACE);
        expectTargetRefusal("example..Broken", "foo", "()V", SurgeryRefusal.TARGET_SYNTAX);
        expectTargetRefusal("example.Broken", "bad name", "()V", SurgeryRefusal.TARGET_SYNTAX);
        expectTargetRefusal("example.Broken", "<init>", "()V", SurgeryRefusal.CONSTRUCTOR);
        expectTargetRefusal("example.Broken", "foo", "not-a-descriptor",
                SurgeryRefusal.DESCRIPTOR);
        expectTargetRefusal("example.Broken", "foo", "(I", SurgeryRefusal.DESCRIPTOR);
        // Static methods are not special-cased: they are patchable, so no refusal.
        check("static target is not refused by the shape check",
                new SurgeryTarget("example.Broken", "staticFoo", "()V").valid());
    }

    private static void expectTargetRefusal(String owner, String name, String descriptor,
            SurgeryRefusal expected) {
        SurgeryTarget target = new SurgeryTarget(owner, name, descriptor);
        check("target refused " + expected + ": " + target.key(),
                target.check() == expected);
    }

    private static void testEntryRefusals() {
        SurgeryTarget intTarget = new SurgeryTarget("example.Broken", "number", "()I");
        SurgeryTarget voidTarget = new SurgeryTarget("example.Broken", "ping", "()V");
        SurgeryTarget textTarget = new SurgeryTarget("example.Broken", "text",
                "()Ljava/lang/String;");
        SurgeryTarget objectTarget = new SurgeryTarget("example.Broken", "object",
                "()Ljava/lang/Object;");

        check("noop entry is legal", SurgeryEntry.noop(intTarget).check() == null);
        check("constant on void refused",
                new SurgeryEntry(voidTarget, SurgeryMode.CONSTANT, "1", null, "", true)
                        .check() == SurgeryRefusal.CONSTANT_TYPE);
        check("constant on object (not String) refused",
                new SurgeryEntry(objectTarget, SurgeryMode.CONSTANT, "x", null, "", true)
                        .check() == SurgeryRefusal.CONSTANT_TYPE);
        check("constant String on int refused",
                new SurgeryEntry(intTarget, SurgeryMode.CONSTANT, "hello", null, "", true)
                        .check() == SurgeryRefusal.CONSTANT_VALUE);
        check("constant int on int accepted",
                new SurgeryEntry(intTarget, SurgeryMode.CONSTANT, "42", null, "", true)
                        .check() == null);
        check("constant boolean accepted",
                new SurgeryEntry(new SurgeryTarget("example.Broken", "flag", "()Z"),
                        SurgeryMode.CONSTANT, "true", null, "", true).check() == null);
        check("constant String on String accepted",
                new SurgeryEntry(textTarget, SurgeryMode.CONSTANT, "hi", null, "", true)
                        .check() == null);
        check("throw default exception accepted",
                new SurgeryEntry(voidTarget, SurgeryMode.THROW, "", null, "boom", true)
                        .check() == null);
        check("throw bad exception name refused",
                new SurgeryEntry(voidTarget, SurgeryMode.THROW, "", "bad name!", "boom", true)
                        .check() == SurgeryRefusal.EXCEPTION_TYPE);
        check("disabled entry effective mode is skip",
                SurgeryEntry.noop(intTarget).withEnabled(false).effectiveMode()
                        == SurgeryMode.SKIP);
    }

    // ---------------------------------------------------------------- profile

    private static void testProfileRoundTrip() throws Exception {
        SurgeryProfile profile = SurgeryProfile.empty();
        SurgeryEntry a = new SurgeryEntry(
                new SurgeryTarget("net.minecraft.world.item.ItemStack", "getMaxStackSize", "()I"),
                SurgeryMode.CONSTANT, "1", SurgeryEntry.DEFAULT_EXCEPTION, "", true);
        SurgeryEntry b = new SurgeryEntry(
                new SurgeryTarget("example.Broken", "ping", "()V"),
                SurgeryMode.THROW, "", "java.lang.IllegalStateException", "stop", true);
        SurgeryEntry skipped = new SurgeryEntry(
                new SurgeryTarget("example.Broken", "number", "()I"),
                SurgeryMode.NOOP, "", SurgeryEntry.DEFAULT_EXCEPTION, "", false);
        check("add a", profile.add(a) == null);
        check("add b", profile.add(b) == null);
        check("add skip", profile.add(skipped) == null);
        check("active count ignores disabled", profile.activeCount() == 2);
        Path file = temp.resolve("surgery.json");
        profile.write(file);
        check("profile file written", Files.isRegularFile(file));
        SurgeryProfile.Loaded loaded = SurgeryProfile.read(file);
        check("profile reload has no problems", loaded.problems().isEmpty());
        check("profile reload is not whole-refused", !loaded.wholeRefused());
        check("profile reload size", loaded.profile().size() == 3);
        check("profile reload keeps mode", loaded.profile().find(b.key()).mode()
                == SurgeryMode.THROW);
        check("profile reload keeps message", loaded.profile().find(b.key()).message()
                .equals("stop"));
        check("profile reload keeps disabled flag",
                !loaded.profile().find(skipped.key()).enabled());
        check("profile json has version 1", profile.toJson().contains("\"version\": 1"));
        check("profile json is readable text",
                new String(profile.toJson().getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8).contains("getMaxStackSize"));

        check("duplicate refused", profile.add(a).code() == SurgeryRefusal.DUPLICATE);
        check("remove by exact key", profile.remove(b.key()));
        check("remove again is false", !profile.remove(b.key()));
        check("missing file is empty and clean",
                SurgeryProfile.read(temp.resolve("nope.json")).profile().size() == 0);
    }

    private static void testProfileRefusals() throws Exception {
        SurgeryProfile.Loaded badVersion = SurgeryProfile.parse(
                "{\"version\": 99, \"entries\": []}");
        check("version 99 whole-refused", badVersion.wholeRefused());
        check("version 99 code", hasProblem(badVersion, SurgeryRefusal.PROFILE_VERSION));
        check("version 99 patches nothing", badVersion.profile().size() == 0);

        SurgeryProfile.Loaded malformed = SurgeryProfile.parse("{\"version\": 1, \"entries\": [");
        check("malformed whole-refused", malformed.wholeRefused());
        check("malformed code", hasProblem(malformed, SurgeryRefusal.PROFILE_MALFORMED));

        SurgeryProfile.Loaded namespace = SurgeryProfile.parse("{\"version\": 1, \"entries\": ["
                + entryJson("java.lang.String", "length", "()I", "noop", "true")
                + "]}");
        check("namespace entry refused", hasProblem(namespace, SurgeryRefusal.NAMESPACE));
        check("namespace entry dropped", namespace.profile().size() == 0);
        check("namespace entry does not refuse the file", !namespace.wholeRefused());

        SurgeryProfile.Loaded duplicate = SurgeryProfile.parse("{\"version\": 1, \"entries\": ["
                + entryJson("example.Broken", "number", "()I", "noop", "true") + ","
                + entryJson("example.Broken", "number", "()I", "noop", "true")
                + "]}");
        check("duplicate entry refused", hasProblem(duplicate, SurgeryRefusal.DUPLICATE));
        check("duplicate keeps one row", duplicate.profile().size() == 1);

        // Over-cap active profile: 17 active rows, one over MAX_ACTIVE.
        StringBuilder overActive = new StringBuilder("{\"version\": 1, \"entries\": [");
        for (int i = 0; i < SurgeryProfile.MAX_ACTIVE + 1; i++) {
            if (i > 0) {
                overActive.append(',');
            }
            overActive.append(entryJson("example.Over", "m" + i, "()V", "noop", "true"));
        }
        overActive.append("]}");
        SurgeryProfile.Loaded over = SurgeryProfile.parse(overActive.toString());
        check("over-cap active whole-refused", over.wholeRefused());
        check("over-cap active code", hasProblem(over, SurgeryRefusal.OVER_CAP));
        check("over-cap active patches nothing", over.profile().size() == 0);

        // Over-cap rows: 33 skip rows (active cap not hit, row cap is).
        StringBuilder overRows = new StringBuilder("{\"version\": 1, \"entries\": [");
        for (int i = 0; i < SurgeryProfile.MAX_ENTRIES + 1; i++) {
            if (i > 0) {
                overRows.append(',');
            }
            overRows.append(entryJson("example.Over", "s" + i, "()V", "skip", "true"));
        }
        overRows.append("]}");
        SurgeryProfile.Loaded rows = SurgeryProfile.parse(overRows.toString());
        check("over-cap rows whole-refused", rows.wholeRefused());
        check("over-cap rows code", hasProblem(rows, SurgeryRefusal.OVER_CAP));
        check("over-cap rows patches nothing", rows.profile().size() == 0);

        // add() obeys both caps.
        SurgeryProfile activeCap = SurgeryProfile.empty();
        for (int i = 0; i < SurgeryProfile.MAX_ACTIVE; i++) {
            activeCap.add(new SurgeryEntry(new SurgeryTarget("example.Cap", "m" + i, "()V"),
                    SurgeryMode.NOOP, "", SurgeryEntry.DEFAULT_EXCEPTION, "", true));
        }
        check("add stops at active cap",
                activeCap.add(new SurgeryEntry(new SurgeryTarget("example.Cap", "extra", "()V"),
                        SurgeryMode.NOOP, "", SurgeryEntry.DEFAULT_EXCEPTION, "", true))
                        .code() == SurgeryRefusal.OVER_CAP);
    }

    private static String entryJson(String owner, String name, String descriptor, String mode,
            String enabled) {
        return "{\"owner\":\"" + owner + "\",\"name\":\"" + name + "\",\"descriptor\":\""
                + descriptor + "\",\"mode\":\"" + mode + "\",\"enabled\":" + enabled + "}";
    }

    private static boolean hasProblem(SurgeryProfile.Loaded loaded, SurgeryRefusal code) {
        for (SurgeryProblem problem : loaded.problems()) {
            if (problem.code() == code) {
                return true;
            }
        }
        return false;
    }

    // --------------------------------------------------------------- resolver

    private static void testResolver() {
        List<MethodRef> candidates = List.of(
                new MethodRef("net.minecraft.world.entity.player.Player", "drop",
                        "(Lnet/minecraft/world/item/ItemStack;Z)Lnet/minecraft/world/entity/item/ItemEntity;",
                        Opcodes.ACC_PUBLIC),
                new MethodRef("net.minecraft.world.entity.player.Player", "drop",
                        "(Lnet/minecraft/world/item/ItemStack;ZZ)Lnet/minecraft/world/entity/item/ItemEntity;",
                        Opcodes.ACC_PUBLIC));
        check("bare name is ambiguous",
                SurgeryResolver.resolve(candidates, "Player", "drop", "").refusal()
                        == SurgeryRefusal.AMBIGUOUS);
        check("bare name detail counts candidates",
                SurgeryResolver.resolve(candidates, "Player", "drop", "").detail()
                        .contains("candidates=2"));
        SurgeryResolver.Resolution exact = SurgeryResolver.resolve(candidates,
                "net.minecraft.world.entity.player.Player", "drop",
                "(Lnet/minecraft/world/item/ItemStack;ZZ)Lnet/minecraft/world/entity/item/ItemEntity;");
        check("exact descriptor resolves", exact.ok());
        check("exact descriptor owner", exact.method().owner().endsWith("Player"));
        check("unknown method is not found",
                SurgeryResolver.resolve(candidates, "Player", "nope", "").refusal()
                        == SurgeryRefusal.NOT_FOUND);
        check("wrong descriptor is not found",
                SurgeryResolver.resolve(candidates, "Player", "drop", "(I)V").refusal()
                        == SurgeryRefusal.NOT_FOUND);
        check("wrong owner is not found",
                SurgeryResolver.resolve(candidates, "Player", "drop", "").refusal()
                        == SurgeryRefusal.AMBIGUOUS);
        check("abstract method refused", SurgeryResolver.resolve(List.of(
                new MethodRef("example.Abstract", "m", "()V", Opcodes.ACC_ABSTRACT)),
                "example.Abstract", "m", "()V").refusal() == SurgeryRefusal.ABSTRACT);
        check("native method refused", SurgeryResolver.resolve(List.of(
                new MethodRef("example.Native", "m", "()V", Opcodes.ACC_NATIVE)),
                "example.Native", "m", "()V").refusal() == SurgeryRefusal.NATIVE);
    }

    // --------------------------------------------------------------- rewriter

    private static void testRewrites() throws Exception {
        byte[] original = fixtureBytes();
        check("fixture parses", new ClassReader(original).getClassName().equals(FIXTURE));

        byte[] noop = SurgeryRewriter.rewriteClass(original, SurgeryEntry.noop(
                new SurgeryTarget("toolkit.surgery.Fixture", "number", "()I")));
        check("noop verify clean", SurgeryRewriter.verify(noop).isEmpty());
        check("noop int returns 0", invokeInt(noop, "number", new Class<?>[0]) == 0);
        check("noop int leaves neighbour untouched",
                invokeInt(noop, "numberExtra", new Class<?>[0]) == 8);

        byte[] noopText = SurgeryRewriter.rewriteClass(original, SurgeryEntry.noop(
                new SurgeryTarget("toolkit.surgery.Fixture", "text", "()Ljava/lang/String;")));
        check("noop reference verify clean", SurgeryRewriter.verify(noopText).isEmpty());
        check("noop reference returns null", invokeObject(noopText, "text") == null);

        byte[] noopVoid = SurgeryRewriter.rewriteClass(original, SurgeryEntry.noop(
                new SurgeryTarget("toolkit.surgery.Fixture", "ping", "()V")));
        check("noop void verify clean", SurgeryRewriter.verify(noopVoid).isEmpty());
        invokeVoid(noopVoid, "ping");

        byte[] noopLong = SurgeryRewriter.rewriteClass(original, SurgeryEntry.noop(
                new SurgeryTarget("toolkit.surgery.Fixture", "big", "()J")));
        check("noop long verify clean", SurgeryRewriter.verify(noopLong).isEmpty());
        check("noop long returns 0", invokeLong(noopLong, "big") == 0L);

        byte[] noopDouble = SurgeryRewriter.rewriteClass(original, SurgeryEntry.noop(
                new SurgeryTarget("toolkit.surgery.Fixture", "ratio", "()D")));
        check("noop double verify clean", SurgeryRewriter.verify(noopDouble).isEmpty());
        check("noop double returns 0", invokeDouble(noopDouble, "ratio") == 0.0D);

        byte[] noopFlag = SurgeryRewriter.rewriteClass(original, SurgeryEntry.noop(
                new SurgeryTarget("toolkit.surgery.Fixture", "flag", "()Z")));
        check("noop boolean verify clean", SurgeryRewriter.verify(noopFlag).isEmpty());
        check("noop boolean returns false", !invokeBoolean(noopFlag, "flag"));

        byte[] constantInt = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "number", "()I"),
                SurgeryMode.CONSTANT, "42", null, "", true));
        check("constant int verify clean", SurgeryRewriter.verify(constantInt).isEmpty());
        check("constant int returns 42", invokeInt(constantInt, "number", new Class<?>[0]) == 42);

        byte[] constantString = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "text", "()Ljava/lang/String;"),
                SurgeryMode.CONSTANT, "patched", null, "", true));
        check("constant String verify clean", SurgeryRewriter.verify(constantString).isEmpty());
        check("constant String returns patched",
                "patched".equals(invokeObject(constantString, "text")));

        byte[] constantLong = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "big", "()J"),
                SurgeryMode.CONSTANT, "1234567890123", null, "", true));
        check("constant long verify clean", SurgeryRewriter.verify(constantLong).isEmpty());
        check("constant long returns value",
                invokeLong(constantLong, "big") == 1234567890123L);

        byte[] constantFlag = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "flag", "()Z"),
                SurgeryMode.CONSTANT, "true", null, "", true));
        check("constant boolean verify clean", SurgeryRewriter.verify(constantFlag).isEmpty());
        check("constant boolean returns true", invokeBoolean(constantFlag, "flag"));

        byte[] constantDouble = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "ratio", "()D"),
                SurgeryMode.CONSTANT, "1.25", null, "", true));
        check("constant double verify clean", SurgeryRewriter.verify(constantDouble).isEmpty());
        check("constant double returns value",
                Math.abs(invokeDouble(constantDouble, "ratio") - 1.25D) < 1e-9);

        byte[] throwing = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "boom", "()V"),
                SurgeryMode.THROW, "", "java.lang.RuntimeException", "surgery", true));
        check("throw verify clean", SurgeryRewriter.verify(throwing).isEmpty());
        check("throw throws RuntimeException('surgery')", throwsRuntime(throwing, "boom"));

        byte[] skipped = SurgeryRewriter.rewriteClass(original, new SurgeryEntry(
                new SurgeryTarget("toolkit.surgery.Fixture", "number", "()I"),
                SurgeryMode.SKIP, "", null, "", true));
        check("skip verify clean", SurgeryRewriter.verify(skipped).isEmpty());
        check("skip leaves the body untouched",
                invokeInt(skipped, "number", new Class<?>[0]) == 7);

        check("verifier rejects garbage", !SurgeryRewriter.verify(
                new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE}).isEmpty());

        ClassNode fixtureNode = node(original);
        MethodNode number = SurgeryRewriter.findExact(fixtureNode,
                new SurgeryTarget("toolkit.surgery.Fixture", "number", "()I"));
        check("findExact finds the one method", number != null);
        boolean rejected = false;
        try {
            SurgeryRewriter.rewrite(number, SurgeryEntry.noop(new SurgeryTarget(
                    "toolkit.surgery.Fixture", "text", "()Ljava/lang/String;")));
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check("rewrite refuses a method that does not match the target", rejected);
    }

    private static void testExactMatching() throws Exception {
        // A target on a prefix class must not touch the real fixture class.
        SurgeryEntry prefix = SurgeryEntry.noop(new SurgeryTarget(
                "toolkit.surgery.Fixtur", "number", "()I"));
        check("prefix class target is legal syntax", prefix.check() == null);
        boolean prefixRejected = false;
        try {
            SurgeryRewriter.rewriteClass(fixtureBytes(), prefix);
        } catch (IllegalArgumentException expected) {
            prefixRejected = true;
        }
        check("prefix class cannot rewrite a different owner", prefixRejected);

        // A prefix method name must not touch "numberExtra" or "number".
        boolean methodPrefixRejected = false;
        try {
            SurgeryRewriter.rewriteClass(fixtureBytes(),
                    SurgeryEntry.noop(new SurgeryTarget("toolkit.surgery.Fixture", "numbe", "()I")));
        } catch (IllegalArgumentException expected) {
            methodPrefixRejected = true;
        }
        check("prefix method cannot rewrite a different method", methodPrefixRejected);
    }

    // -------------------------------------------------------------- processor

    private static void testProcessor() throws Exception {
        SurgeryClassProcessor.resetForTest();
        Path profilePath = temp.resolve("processor-profile.json");
        String owner = "toolkit.surgery.Fixture";
        SurgeryProfile profile = SurgeryProfile.empty();
        profile.add(new SurgeryEntry(new SurgeryTarget(owner, "number", "()I"),
                SurgeryMode.CONSTANT, "42", null, "", true));
        profile.write(profilePath);
        try {
            SurgeryClassProcessor processor = new SurgeryClassProcessor(profilePath);
            check("processor name", processor.name().path().equals("method_surgery"));
            check("handles exact class", processor.handlesClass(selection(FIXTURE)));
            check("does not handle a prefix class",
                    !processor.handlesClass(selection("toolkit/surgery/Fixture2")));
            ClassNode node = node(fixtureBytes());
            ClassProcessor.ComputeFlags flags = processor.processClass(context(node));
            check("processor requests COMPUTE_MAXS",
                    flags == ClassProcessor.ComputeFlags.COMPUTE_MAXS);
            byte[] patched = SurgeryRewriter.writeClass(node);
            check("processor patched class verifies", SurgeryRewriter.verify(patched).isEmpty());
            check("processor patch is observable",
                    invokeInt(patched, "number", new Class<?>[0]) == 42);
            check("processor counted one patch", SurgeryClassProcessor.appliedCount() == 1);
            check("processor retained originals", SurgeryOriginalStore.size() == 1);
        } finally {
            SurgeryClassProcessor.resetForTest();
        }

        // Method prefix: class handled, exact method missing -> NO_REWRITE, no patch.
        Path prefixMethod = temp.resolve("processor-method-prefix.json");
        SurgeryProfile prefixProfile = SurgeryProfile.empty();
        prefixProfile.add(new SurgeryEntry(new SurgeryTarget(owner, "numbe", "()I"),
                SurgeryMode.NOOP, "", null, "", true));
        prefixProfile.write(prefixMethod);
        SurgeryClassProcessor.resetForTest();
        try {
            SurgeryClassProcessor processor = new SurgeryClassProcessor(prefixMethod);
            check("method-prefix profile handles the class",
                    processor.handlesClass(selection(FIXTURE)));
            ClassNode node = node(fixtureBytes());
            check("method-prefix processClass is NO_REWRITE",
                    processor.processClass(context(node))
                            == ClassProcessor.ComputeFlags.NO_REWRITE);
            check("method-prefix patched nothing",
                    SurgeryClassProcessor.appliedCount() == 0);
            check("method-prefix body untouched",
                    invokeInt(SurgeryRewriter.writeClass(node), "number", new Class<?>[0]) == 7);
        } finally {
            SurgeryClassProcessor.resetForTest();
        }

        // java.* target: profile reader refuses it, processor never handles it.
        Path javaProfile = temp.resolve("processor-java.json");
        Files.writeString(javaProfile, "{\"version\": 1, \"entries\": ["
                + entryJson("java.lang.String", "length", "()I", "noop", "true") + "]}",
                StandardCharsets.UTF_8);
        SurgeryClassProcessor.resetForTest();
        try {
            SurgeryClassProcessor processor = new SurgeryClassProcessor(javaProfile);
            check("java target is not handled",
                    !processor.handlesClass(selection("java/lang/String")));
            check("java target patched nothing",
                    SurgeryClassProcessor.appliedCount() == 0);
        } finally {
            SurgeryClassProcessor.resetForTest();
        }

        // Over-cap file: refused whole, so no class is handled.
        Path overProfile = temp.resolve("processor-over.json");
        StringBuilder over = new StringBuilder("{\"version\": 1, \"entries\": [");
        for (int i = 0; i < SurgeryProfile.MAX_ACTIVE + 1; i++) {
            if (i > 0) {
                over.append(',');
            }
            over.append(entryJson(owner, "m" + i, "()V", "noop", "true"));
        }
        over.append("]}");
        Files.writeString(overProfile, over.toString(), StandardCharsets.UTF_8);
        SurgeryClassProcessor.resetForTest();
        try {
            SurgeryClassProcessor processor = new SurgeryClassProcessor(overProfile);
            check("over-cap profile handles nothing",
                    !processor.handlesClass(selection(FIXTURE)));
            check("over-cap profile patched nothing",
                    SurgeryClassProcessor.appliedCount() == 0);
        } finally {
            SurgeryClassProcessor.resetForTest();
        }

        // Missing profile is a clean no-op.
        SurgeryClassProcessor.resetForTest();
        try {
            SurgeryClassProcessor processor = new SurgeryClassProcessor(
                    temp.resolve("does-not-exist.json"));
            check("missing profile handles nothing",
                    !processor.handlesClass(selection(FIXTURE)));
            check("missing profile patched nothing",
                    SurgeryClassProcessor.appliedCount() == 0);
        } finally {
            SurgeryClassProcessor.resetForTest();
        }
    }

    private static void testOriginalStore() {
        SurgeryOriginalStore.clear();
        byte[] bytes = {1, 2, 3, 4};
        check("original store keeps bytes", SurgeryOriginalStore.keep("example.A", bytes));
        bytes[0] = 99;
        check("original store keeps a defensive copy",
                SurgeryOriginalStore.get("example.A")[0] == 1);
        byte[] read = SurgeryOriginalStore.get("example.A");
        read[1] = 77;
        check("original store returns a defensive copy",
                SurgeryOriginalStore.get("example.A")[1] == 2);
        check("original store size", SurgeryOriginalStore.size() == 1);
        check("original store total bytes", SurgeryOriginalStore.totalBytes() == 4);
        SurgeryOriginalStore.clear();
        check("original store clear", SurgeryOriginalStore.size() == 0);
    }

    private static void testServiceRegistration() throws Exception {
        Path serviceFile = Path.of(System.getProperty("toolkit.source.dir", "src"))
                .resolve("main/resources/META-INF/services/"
                        + "net.neoforged.neoforgespi.transformation.ClassProcessorProvider");
        check("service file exists: " + serviceFile, Files.isRegularFile(serviceFile));
        String content = Files.readString(serviceFile, StandardCharsets.UTF_8).trim();
        check("service file names the provider",
                content.equals("dev.toolkit.client.surgery.SurgeryProcessorProvider"));
        Class<?> providerClass = Class.forName(content);
        check("provider implements ClassProcessorProvider",
                ClassProcessorProvider.class.isAssignableFrom(providerClass));
        Class<?> processor = Class.forName("dev.toolkit.client.surgery.SurgeryClassProcessor");
        check("processor implements ClassProcessor",
                ClassProcessor.class.isAssignableFrom(processor));

        // A plain-JVM ServiceLoader pass proves the provider is instantiable and
        // contributes a processor; FML's own plugin loader is what runs in game,
        // and its pickup is the one thing the live run must still confirm.
        java.util.ServiceLoader<ClassProcessorProvider> services =
                java.util.ServiceLoader.load(ClassProcessorProvider.class);
        java.util.List<ClassProcessorProvider> providers = new java.util.ArrayList<>();
        services.forEach(providers::add);
        boolean found = providers.stream().anyMatch(provider ->
                provider.getClass().getName()
                        .equals("dev.toolkit.client.surgery.SurgeryProcessorProvider"));
        check("ServiceLoader discovers the provider", found);
        ClassProcessorProvider provider = providers.stream()
                .filter(candidate -> candidate.getClass().getName()
                        .equals("dev.toolkit.client.surgery.SurgeryProcessorProvider"))
                .findFirst().orElse(null);
        check("provider instance exists", provider != null);
        if (provider != null) {
            java.util.List<ClassProcessor> collected = new java.util.ArrayList<>();
            provider.createProcessors(new ClassProcessorProvider.Context(), collected::add);
            check("provider contributes one processor", collected.size() == 1);
            check("contributed processor has the expected name", collected.size() == 1
                    && collected.get(0).name().equals(SurgeryClassProcessor.NAME));
        }
    }

    // ---------------------------------------------------------------- fixture

    /** A small Java 17 class whose methods return visible non-default values. */
    private static byte[] fixtureBytes() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, FIXTURE, null,
                "java/lang/Object", null);
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        method(writer, "number", "()I", Opcodes.IRETURN, 7);
        method(writer, "numberExtra", "()I", Opcodes.IRETURN, 8);
        method(writer, "text", "()Ljava/lang/String;", Opcodes.ARETURN, "original");
        method(writer, "big", "()J", Opcodes.LRETURN, 9L);
        method(writer, "ratio", "()D", Opcodes.DRETURN, 2.5D);
        method(writer, "flag", "()Z", Opcodes.IRETURN, 1);

        MethodVisitor ping = writer.visitMethod(Opcodes.ACC_PUBLIC, "ping", "()V", null, null);
        ping.visitCode();
        ping.visitInsn(Opcodes.RETURN);
        ping.visitMaxs(0, 0);
        ping.visitEnd();

        MethodVisitor boom = writer.visitMethod(Opcodes.ACC_PUBLIC, "boom", "()V", null, null);
        boom.visitCode();
        boom.visitInsn(Opcodes.RETURN);
        boom.visitMaxs(0, 0);
        boom.visitEnd();

        MethodVisitor add = writer.visitMethod(Opcodes.ACC_PUBLIC, "add", "(II)I", null, null);
        add.visitCode();
        add.visitVarInsn(Opcodes.ILOAD, 1);
        add.visitVarInsn(Opcodes.ILOAD, 2);
        add.visitInsn(Opcodes.IADD);
        add.visitInsn(Opcodes.IRETURN);
        add.visitMaxs(0, 0);
        add.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void method(ClassWriter writer, String name, String descriptor,
            int returnOpcode, Object value) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, name, descriptor, null, null);
        method.visitCode();
        if (value instanceof Integer intValue) {
            method.visitLdcInsn(intValue);
        } else if (value instanceof Long longValue) {
            method.visitLdcInsn(longValue);
        } else if (value instanceof Double doubleValue) {
            method.visitLdcInsn(doubleValue);
        } else if (value instanceof String text) {
            method.visitLdcInsn(text);
        }
        method.visitInsn(returnOpcode);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    // -------------------------------------------------------------- invocation

    private static ClassNode node(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static ClassProcessor.SelectionContext selection(String internalName) {
        return new ClassProcessor.SelectionContext(Type.getObjectType(internalName), false);
    }

    private static ClassProcessor.TransformationContext context(ClassNode node) {
        BiConsumer<String, String[]> audit = (key, values) -> {};
        Supplier<byte[]> sha = () -> new byte[32];
        return new ClassProcessor.TransformationContext(Type.getObjectType(FIXTURE), node,
                false, audit, sha);
    }

    private static Class<?> load(byte[] bytes) throws Exception {
        ClassLoader loader = new ClassLoader(SurgerySelfTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(FIXTURE.replace('/', '.'))) {
                    return defineClass(name, bytes, 0, bytes.length);
                }
                throw new ClassNotFoundException(name);
            }
        };
        return loader.loadClass(FIXTURE.replace('/', '.'));
    }

    private static Object instance(Class<?> type) throws Exception {
        return type.getDeclaredConstructor().newInstance();
    }

    private static Object invoke(byte[] bytes, String name, Class<?>[] parameters,
            Object... args) throws Exception {
        Class<?> type = load(bytes);
        return type.getMethod(name, parameters).invoke(instance(type), args);
    }

    private static int invokeInt(byte[] bytes, String name, Class<?>[] parameters,
            Object... args) throws Exception {
        return (Integer) invoke(bytes, name, parameters, args);
    }

    private static long invokeLong(byte[] bytes, String name) throws Exception {
        return (Long) invoke(bytes, name, new Class<?>[0]);
    }

    private static double invokeDouble(byte[] bytes, String name) throws Exception {
        return (Double) invoke(bytes, name, new Class<?>[0]);
    }

    private static boolean invokeBoolean(byte[] bytes, String name) throws Exception {
        return (Boolean) invoke(bytes, name, new Class<?>[0]);
    }

    private static Object invokeObject(byte[] bytes, String name) throws Exception {
        return invoke(bytes, name, new Class<?>[0]);
    }

    private static void invokeVoid(byte[] bytes, String name) throws Exception {
        invoke(bytes, name, new Class<?>[0]);
    }

    private static boolean throwsRuntime(byte[] bytes, String name) {
        try {
            invokeVoid(bytes, name);
            return false;
        } catch (InvocationTargetException expected) {
            Throwable cause = expected.getCause();
            return cause instanceof RuntimeException
                    && "surgery".equals(cause.getMessage());
        } catch (Exception other) {
            return false;
        }
    }

    // ---------------------------------------------------------------- harness

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("[SurgerySelfTest] FAIL " + name);
        }
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // best effort temp cleanup
                }
            });
        } catch (Exception ignored) {
            // best effort temp cleanup
        }
    }
}
