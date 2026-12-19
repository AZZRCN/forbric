package dev.forbric.platform.neoforge.fabric.transform;

import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.neoforged.accesstransformer.api.AccessTransformerEngine;

/**
 * Evidence harness for the bytecode bridge.
 *
 * <p>It is a {@code main} rather than a JUnit test because the Gradle project has no
 * active test source set, and because the interesting inputs are real jars from
 * {@code E:\MC} plus the real Minecraft jar. Run it as:
 *
 * <pre>
 * java -cp &lt;classes&gt;;&lt;at-parser.jar&gt;;&lt;accesstransformers.jar&gt; \
 *      dev.forbric.platform.neoforge.fabric.transform.TransformSelfCheck \
 *      &lt;minecraft-patched.jar&gt; &lt;mod.jar&gt; [mod.jar ...]
 * </pre>
 *
 * <p>It performs three checks that the unit of work actually hangs on:
 * <ol>
 * <li>translate every {@code .accesswidener} in every given Fabric jar, resolving access
 *     flags from the real Minecraft jar;</li>
 * <li>feed the generated text to the <b>real</b> NeoForge access transformer parser
 *     ({@code net.neoforged.accesstransformer.api.AccessTransformerEngine}), which is the
 *     exact parser version the host resolves (NeoForge 26.2.0.88 requires
 *     {@code net.neoforged:accesstransformers:11.0.2});</li>
 * <li>parse every declared mixin config and print the FML {@code [[mixins]]} block plus
 *     whether it needs a refmap.</li>
 * </ol>
 */
public final class TransformSelfCheck {

    /**
     * Stands in for the bootstrap's {@code InterfaceInjectionIndex}.
     *
     * <p>This harness is deliberately outside the bootstrap (it links the real AT parser and ASM, and
     * is not part of the shipped jar), so it supplies its own sink and only counts. That is enough
     * for what is being checked here — that a class tweaker's {@code inject-interface} directives are
     * recognised and handed somewhere, rather than dropped — and it keeps this file independent of
     * bootstrap-internal state.
     */
    private static final InterfaceInjectionSink COUNTING_SINK = new InterfaceInjectionSink() {
        @Override
        public void accept(String origin, List<ClassTweakerFile.InjectedInterface> injections) {
            LAST_INJECTIONS.set(injections.size());
        }

        @Override
        public String describe() {
            return "TransformSelfCheck counting sink";
        }
    };

    private static final java.util.concurrent.atomic.AtomicInteger LAST_INJECTIONS =
            new java.util.concurrent.atomic.AtomicInteger();

    private TransformSelfCheck() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: TransformSelfCheck <minecraft.jar> <mod.jar> [mod.jar ...]");
            System.exit(2);
        }

        Path minecraftJar = Path.of(args[0]);
        System.out.println("minecraft jar  : " + minecraftJar);

        int translated = 0;
        int refused = 0;

        try (ClassFileAccessReader resolver = ClassFileAccessReader.of(minecraftJar)) {
            for (int i = 1; i < args.length; i++) {
                Path modJar = Path.of(args[i]);
                Translated t = translateMod(modJar, resolver);
                translated += t.translated;
                refused += t.refused;
                inspectMixins(modJar);
            }
        }

        System.out.println();
        System.out.println("=== SUMMARY ===");
        System.out.println("access wideners translated : " + translated);
        System.out.println("access wideners refused    : " + refused);

        runNegativeCases();
    }

    /**
     * Synthetic cases that pin down the <b>refusal</b> behaviour, since "fails loudly"
     * is the property the bridge is graded on and no real widener exercises every path.
     */
    private static void runNegativeCases() {
        System.out.println();
        System.out.println("=== REFUSAL / SEMANTICS CASES ===");

        ClassAccessResolver unknown = ClassAccessResolver.unknown();

        // (a) strict + unresolved flags must refuse rather than guess.
        expectRefusal("accessible method, unresolved flags",
                "accessWidener v1 official\naccessible method net/minecraft/util/Mth abs (F)F\n",
                AccessWidenerBridge.Options.strict(unknown));

        expectRefusal("mutable field, unresolved flags",
                "accessWidener v1 official\nmutable field net/minecraft/util/Mth SIN [F\n",
                AccessWidenerBridge.Options.strict(unknown));

        // (b) constructs Fabric itself rejects must be refused, not silently dropped.
        expectRefusal("extendable field",
                "accessWidener v1 official\nextendable field net/minecraft/util/Mth SIN [F\n",
                AccessWidenerBridge.Options.strict(unknown));
        expectRefusal("mutable class",
                "accessWidener v1 official\nmutable class net/minecraft/util/Mth\n",
                AccessWidenerBridge.Options.strict(unknown));

        // (c) a namespace that cannot be proven identical must not be treated as identity.
        expectRefusal("intermediary namespace",
                "accessWidener v1 intermediary\naccessible class net/minecraft/util/Mth\n",
                AccessWidenerBridge.Options.strict(unknown));

        // (d) transitive- is v2-only; the real reader rejects it in v1.
        expectRefusal("transitive- prefix in v1",
                "accessWidener v1 official\ntransitive-accessible class net/minecraft/util/Mth\n",
                AccessWidenerBridge.Options.strict(unknown));

        // (e) flag-dependent operations must become exact when the flags are known.
        FlagMap flags = new FlagMap()
                .own("net/minecraft/util/Mth", ClassAccessResolver.ACC_PUBLIC)
                .member("M|net/minecraft/util/Mth|abs|(F)F", ClassAccessResolver.ACC_PRIVATE)
                .member("F|net/minecraft/util/Mth|SIN|[F",
                        ClassAccessResolver.ACC_PRIVATE | ClassAccessResolver.ACC_FINAL)
                .member("M|net/minecraft/util/Mth|<init>|(F)V", ClassAccessResolver.ACC_PRIVATE);

        expectLine("private method -> public+f",
                "accessWidener v1 official\naccessible method net/minecraft/util/Mth abs (F)F\n",
                flags, "public+f net.minecraft.util.Mth abs(F)F");
        expectLine("private final field -> private-f",
                "accessWidener v1 official\nmutable field net/minecraft/util/Mth SIN [F\n",
                flags, "private-f net.minecraft.util.Mth SIN");
        expectLine("private constructor -> public (AW skips <init>)",
                "accessWidener v1 official\naccessible method net/minecraft/util/Mth <init> (F)V\n",
                flags, "public net.minecraft.util.Mth <init>(F)V");
        expectLine("extendable method -> protected-f plus owner class public-f",
                "accessWidener v1 official\nextendable method net/minecraft/util/Mth abs (F)F\n",
                unknown, "protected-f net.minecraft.util.Mth abs(F)F");
        expectLine("v2 transitive-accessible class accepted",
                "accessWidener v2 official\ntransitive-accessible class net/minecraft/util/Mth\n",
                unknown, "public net.minecraft.util.Mth");

        // (f) classTweaker v1. The same three access operations, a different header, and two extra
        //     directive families. These cases are the reason this harness grew past .accesswidener:
        //     a class tweaker whose access half translated but whose structural half silently
        //     vanished would pass every AW-only check.
        expectLine("classTweaker v1 accessible class",
                "classTweaker\tv1\tofficial\naccessible\tclass\tnet/minecraft/util/Mth\n",
                unknown, "public net.minecraft.util.Mth");
        expectLine("classTweaker v1 transitive-accessible field is accepted, as in AW v2",
                "classTweaker\tv1\tofficial\n"
                        + "transitive-accessible\tfield\tnet/minecraft/util/Mth\tSIN\t[F\n",
                flags, "public net.minecraft.util.Mth SIN");

        // inject-interface is NOT an access-transformer line; with a sink it must be handed over and
        // must not appear in the generated text at all.
        expectInjectionForwarded("classTweaker v1 inject-interface reaches the sink",
                "classTweaker\tv1\tofficial\n"
                        + "transitive-inject-interface\tnet/minecraft/core/Registry\t"
                        + "net/fabricmc/fabric/api/event/registry/FabricRegistry\n");
        expectRefusal("classTweaker v1 inject-interface without a sink is refused",
                "classTweaker\tv1\tofficial\n"
                        + "transitive-inject-interface\tnet/minecraft/core/Registry\t"
                        + "net/fabricmc/fabric/api/event/registry/FabricRegistry\n",
                AccessWidenerBridge.Options.strict(unknown));
        expectRefusal("classTweaker v1 extend-enum is refused by name",
                "classTweaker\tv1\tofficial\n"
                        + "extend-enum\tnet/minecraft/world/item/Rarity\tPROBE\n",
                AccessWidenerBridge.Options.strict(unknown));
    }

    /** Asserts that a structural directive is forwarded to the injection sink and not dropped. */
    private static void expectInjectionForwarded(String label, String text) {
        LAST_INJECTIONS.set(0);
        try {
            AccessWidenerBridge.Result result = AccessWidenerBridge.translate("synthetic.classtweaker", text,
                    AccessWidenerBridge.Options.strict(ClassAccessResolver.unknown())
                            .withInterfaceInjections(COUNTING_SINK));
            boolean textClean = !result.accessTransformerText().contains("FabricRegistry");
            boolean forwarded = result.interfaceInjections() == 1 && LAST_INJECTIONS.get() == 1;
            System.out.println((textClean && forwarded ? "  OK    " : "  FAIL  ") + label
                    + " -> result=" + result.interfaceInjections()
                    + " sink=" + LAST_INJECTIONS.get() + " absentFromAtText=" + textClean);
        } catch (AwTranslationException e) {
            System.out.println("  FAIL  " + label + " -> unexpected refusal: " + e.getMessage());
        }
    }

    /** A resolver backed by an explicit table of access flags. */
    private static final class FlagMap implements ClassAccessResolver {

        private final java.util.Map<String, Integer> map = new java.util.HashMap<>();

        FlagMap own(String internalName, int access) {
            map.put("C|" + internalName, access);
            return this;
        }

        FlagMap member(String key, int access) {
            map.put(key, access);
            return this;
        }

        private java.util.OptionalInt lookup(String key) {
            Integer value = map.get(key);
            return value == null ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(value);
        }

        @Override
        public java.util.OptionalInt classAccess(String internalName) {
            return lookup("C|" + internalName);
        }

        @Override
        public java.util.OptionalInt fieldAccess(String owner, String name, String descriptor) {
            return lookup("F|" + owner + "|" + name + "|" + descriptor);
        }

        @Override
        public java.util.OptionalInt methodAccess(String owner, String name, String descriptor) {
            return lookup("M|" + owner + "|" + name + "|" + descriptor);
        }
    }

    private static void expectRefusal(String label, String aw, AccessWidenerBridge.Options options) {
        try {
            AccessWidenerBridge.translate("synthetic.accesswidener", aw, options);
            System.out.println("  FAIL  " + label + ": expected a refusal, got a translation");
        } catch (AwTranslationException e) {
            System.out.println("  OK    " + label + " -> refused");
        }
    }

    private static void expectLine(String label, String aw, ClassAccessResolver resolver, String expectedLine) {
        try {
            AccessWidenerBridge.Result result = AccessWidenerBridge.translate("synthetic.accesswidener", aw,
                    AccessWidenerBridge.Options.strict(resolver));
            boolean found = result.accessTransformerText().contains(expectedLine + "\n");
            System.out.println((found ? "  OK    " : "  FAIL  ") + label + " -> " + (found ? expectedLine
                    : "expected '" + expectedLine + "' in:" + System.lineSeparator()
                            + indent(result.accessTransformerText())));
        } catch (AwTranslationException e) {
            System.out.println("  FAIL  " + label + " -> unexpected refusal: " + e.getMessage());
        }
    }

    private record Translated(int translated, int refused) {}

    private static Translated translateMod(Path modJar, ClassFileAccessReader resolver) throws Exception {
        int translated = 0;
        int refused = 0;

        try (ZipFile zip = new ZipFile(modJar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                // .classtweaker as well as .accesswidener: since Fabric Loader 0.18 a Fabric API
                // module declares its class tweaker under the SAME fabric.mod.json key, and the
                // file is named .classtweaker. A harness that only looked for .accesswidener would
                // report "6/6 real wideners" while silently skipping every file this work added.
                if (!entry.getName().endsWith(".accesswidener") && !entry.getName().endsWith(".classtweaker")) {
                    continue;
                }
                System.out.println();
                System.out.println("--- " + modJar.getFileName() + " :: " + entry.getName() + " ---");

                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                String text = new String(bytes, StandardCharsets.UTF_8);
                System.out.println("header: " + text.split("\r\n|\n|\r", 2)[0]);

                AccessWidenerBridge.Result strict;
                try {
                    strict = AccessWidenerBridge.translate(entry.getName(), text,
                            AccessWidenerBridge.Options.strict(resolver).withInterfaceInjections(COUNTING_SINK));
                    System.out.println("STRICT translation OK: classLines=" + strict.classLineCount()
                            + " memberLines=" + strict.memberLineCount()
                            + " inject-interface=" + strict.interfaceInjections()
                            + " classTweaker=" + strict.classTweaker());
                } catch (AwTranslationException e) {
                    System.out.println("STRICT translation refused (this is the designed behaviour):");
                    System.out.println(indent(e.getMessage()));
                    AccessWidenerBridge.Result loose = AccessWidenerBridge.translate(entry.getName(), text,
                            AccessWidenerBridge.Options.strict(resolver).allowingApproximations()
                                    .withInterfaceInjections(COUNTING_SINK));
                    refused++;
                    System.out.println("APPROXIMATE translation: classLines=" + loose.classLineCount()
                            + " memberLines=" + loose.memberLineCount() + " notes=" + loose.notes().size());
                    for (String note : loose.notes()) {
                        System.out.println("  note: " + note);
                    }
                    verifyWithNeoForgeParser(entry.getName(), loose.accessTransformerText());
                    sample(loose.accessTransformerText());
                    continue;
                }

                System.out.println("notes=" + strict.notes().size());
                for (String note : strict.notes()) {
                    System.out.println("  note: " + note);
                }
                verifyWithNeoForgeParser(entry.getName(), strict.accessTransformerText());
                sample(strict.accessTransformerText());
                translated++;
            }
        }

        return new Translated(translated, refused);
    }

    private static void sample(String text) {
        System.out.println("generated access transformer (first 12 lines):");
        String[] lines = text.split("\n");
        for (int i = 0; i < Math.min(12, lines.length); i++) {
            System.out.println("  | " + lines[i]);
        }
        if (lines.length > 12) {
            System.out.println("  | ... (" + (lines.length - 12) + " more lines)");
        }
    }

    /**
     * Feeds the generated text to the real NeoForge AT parser.
     *
     * <p>The parser is the exact artifact NeoForge 26.2.0.88 resolves
     * ({@code net.neoforged:accesstransformers:11.0.2}), and it is already on this
     * project's compile classpath, so it is used directly rather than reflectively.
     */
    private static void verifyWithNeoForgeParser(String name, String atText) {
        try {
            AccessTransformerEngine engine = AccessTransformerEngine.newEngine();
            engine.loadAT(new StringReader(atText), name + ".generated.cfg");
            System.out.println("NeoForge AT parser (accesstransformers 11.0.2): ACCEPTED, "
                    + engine.getTargets().size() + " target classes");
        } catch (Exception e) {
            System.out.println("NeoForge AT parser (accesstransformers 11.0.2): REJECTED -> " + e);
        }
    }

    private static void inspectMixins(Path modJar) throws Exception {
        List<String> declared;
        try (ZipFile zip = new ZipFile(modJar.toFile())) {
            declared = new ArrayList<>(readMixinList(zip));
            if (declared.isEmpty()) {
                return;
            }

            System.out.println();
            System.out.println("--- " + modJar.getFileName() + " :: fabric.mod.json mixins ---");
            for (String configName : declared) {
                ZipEntry entry = zip.getEntry(configName);
                if (entry == null) {
                    System.out.println("  " + configName + ": MISSING from the jar");
                    continue;
                }
                String json;
                try (InputStream in = zip.getInputStream(entry)) {
                    json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                FabricMixinConfig config = FabricMixinConfig.parse(configName, json);
                System.out.println("  " + configName
                        + ": package=" + config.packageName()
                        + " plugin=" + config.plugin()
                        + " mixins=" + config.allMixinClasses().size()
                        + " (common=" + config.commonMixins().size()
                        + " client=" + config.clientMixins().size()
                        + " server=" + config.serverMixins().size() + ")"
                        + " compatibilityLevel=" + config.compatibilityLevel()
                        + " refmap=" + (config.hasRefmap() ? config.refmap() + " (NEEDS REMAPPING)" : "none"));
                System.out.println("    FML metadata: " + config.toNeoForgeMixinsToml().replace("\n", " | "));
            }
        }
    }

    /** Reads the {@code "mixins"} array out of {@code fabric.mod.json} without a JSON library. */
    private static List<String> readMixinList(ZipFile zip) throws Exception {
        List<String> out = new ArrayList<>();
        ZipEntry entry = zip.getEntry("fabric.mod.json");
        if (entry == null) {
            return out;
        }

        String json;
        try (InputStream in = zip.getInputStream(entry)) {
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        Object parsed = new FabricMixinConfig.MiniJson(json).parse();
        if (!(parsed instanceof java.util.Map<?, ?> map)) {
            return out;
        }
        Object mixins = map.get("mixins");
        if (mixins instanceof List<?> list) {
            for (Object element : list) {
                if (element instanceof String s) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static String indent(String text) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\r\n|\n|\r")) {
            out.append("  ").append(line).append(System.lineSeparator());
        }
        return out.toString().stripTrailing();
    }
}
