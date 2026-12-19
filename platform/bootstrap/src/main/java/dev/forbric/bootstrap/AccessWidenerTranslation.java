package dev.forbric.bootstrap;

import dev.forbric.platform.neoforge.fabric.transform.AccessWidenerBridge;
import dev.forbric.platform.neoforge.fabric.transform.AwTranslationException;
import dev.forbric.platform.neoforge.fabric.transform.ClassFileAccessReader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the Fabric access widener -> NeoForge access transformer translation at discovery time.
 *
 * <h2>Why this is where it is</h2>
 * An access transformer has to exist as a file inside the mod file before
 * {@code FMLLoader.createAccessTransformerService} runs, and that runs while the class-processor
 * set is being built — i.e. before the transforming classloader (and therefore before any
 * game-layer code, including the shim) exists. Measured, not assumed: at
 * {@code ClassProcessor.link()} both {@code FMLLoader.currentClassLoader} and the thread context
 * class loader are still the {@code ResourceMaskingClassLoader}. The discovery-time
 * {@code IModFileReader} is the last place with a handle on the mod's bytes, so it is the only
 * place this can happen.
 *
 * <h2>The translator is not re-implemented here</h2>
 * {@link AccessWidenerBridge} and its collaborators are compiled from the shim's own sources
 * (see {@code build.gradle}): one .java file, two jars. The measurement that qualifies the
 * translator (6/6 real wideners, 3381 members compared, 0 access-flag differences against the
 * real {@code AccessTransformerEngine}) therefore applies to this call site unchanged.
 *
 * <h2>Failure policy</h2>
 * <ul>
 *   <li>A widener that cannot be translated is a <b>hard stop</b>. The alternative — writing an
 *       empty or partial transformer and letting the mod load — produces an
 *       {@code IllegalAccessError} at some unrelated later point, which is precisely the
 *       silently-wrong result this project refuses.</li>
 *   <li>The one escape hatch is {@code -Dforbric.bootstrap.accessWidener=ignore}, and it is
 *       loud: the trace names every directive that was therefore not applied.</li>
 * </ul>
 */
final class AccessWidenerTranslation {

    /** {@code translate} (default) or {@code ignore}. */
    private static final String PROP_POLICY = "forbric.bootstrap.accessWidener";

    static final String POLICY_TRANSLATE = "translate";
    static final String POLICY_IGNORE = "ignore";

    private AccessWidenerTranslation() {
    }

    /**
     * The translated transformer plus everything needed to report it.
     *
     * @param text           the access transformer file contents
     * @param classLines     number of class-level AT lines
     * @param memberLines    number of member-level AT lines
     * @param notes          translator notes (approximations, residuals, no-ops)
     * @param resolverSource where the access flags were read from, or a description of why not
     * @param classTweaker   true when the source file declared itself {@code classTweaker v1}
     * @param injections     {@code inject-interface} directives recorded for the runtime processor
     */
    record Result(String text, int classLines, int memberLines, List<String> notes, String resolverSource,
            boolean classTweaker, int injections) {
        Result {
            notes = List.copyOf(notes);
        }

        int totalLines() {
            return classLines + memberLines;
        }
    }

    static String policy() {
        return System.getProperty(PROP_POLICY, POLICY_TRANSLATE).trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Translates one widener.
     *
     * @param origin the jar-relative name of the widener, used in every diagnostic
     * @param utf8   the widener's bytes
     * @throws AwTranslationException if any directive would have to be guessed
     * @throws IllegalStateException  if no source of game class files could be found
     */
    static Result translate(String origin, byte[] utf8) {
        GameClassSources.Source source = GameClassSources.resolve();
        if (source == null) {
            StringBuilder message = new StringBuilder("Cannot translate access widener " + origin
                    + ": the game's class files could not be located, and the translator refuses to guess "
                    + "field/method access flags (a wrong guess silently widens further than the widener asked). "
                    + "Strategies tried:");
            for (String attempt : GameClassSources.attempts()) {
                message.append("\n  - ").append(attempt);
            }
            message.append("\nSet -D").append("forbric.bootstrap.gameClasses=<minecraft-patched.jar> to point at them.");
            throw new IllegalStateException(message.toString());
        }

        try (ClassFileAccessReader resolver = ClassFileAccessReader.of(source.path())) {
            AccessWidenerBridge.Result result = AccessWidenerBridge.translate(origin,
                    new String(utf8, StandardCharsets.UTF_8),
                    AccessWidenerBridge.Options.strict(resolver).withInterfaceInjections(INJECTION_SINK));
            return new Result(result.accessTransformerText(), result.classLineCount(), result.memberLineCount(),
                    result.notes(), source.path() + " (" + source.discoveredBy() + ")",
                    result.classTweaker(), result.interfaceInjections());
        }
    }

    /**
     * Where a class tweaker's {@code inject-interface} directives go.
     *
     * <p>It is the bootstrap's own {@link InterfaceInjectionIndex}, which the {@code ClassProcessor}
     * reads at class-load time. Passing it here is what makes a {@code classTweaker v1} file
     * translatable <em>completely</em> instead of "the access part of it"; a sink that is missing
     * makes the translator refuse the file by name. See {@code ClassTweakerFile} for why the
     * directive cannot be an access-transformer line.
     */
    private static final dev.forbric.platform.neoforge.fabric.transform.InterfaceInjectionSink INJECTION_SINK =
            new dev.forbric.platform.neoforge.fabric.transform.InterfaceInjectionSink() {
                @Override
                public void accept(String origin,
                        List<dev.forbric.platform.neoforge.fabric.transform.ClassTweakerFile.InjectedInterface>
                                injections) {
                    InterfaceInjectionIndex.record(origin, injections);
                }

                @Override
                public String describe() {
                    return "dev.forbric.bootstrap.InterfaceInjectionIndex (applied by "
                            + "dev.forbric.bootstrap.InterfaceInjectionProcessor before neoforge:mixin)";
                }
            };

    /** Renders the file that goes into the overlay, with its provenance written into it. */
    static String renderFile(String origin, Result result) {
        StringBuilder out = new StringBuilder();
        out.append("# ---------------------------------------------------------------------------\n");
        out.append("# Generated by forbric-bootstrap at mod-discovery time from the Fabric access\n");
        out.append("# widener ").append(origin).append(".\n");
        out.append("#\n");
        out.append("# Translator : dev.forbric.platform.neoforge.fabric.transform.AccessWidenerBridge\n");
        out.append("# Format     : ").append(result.classTweaker()
                ? "classTweaker v1 (Fabric class tweaker; access half is access-widener v2)"
                : "accessWidener").append('\n');
        out.append("# Access flags read from: ").append(result.resolverSource()).append('\n');
        out.append("# Directives : ").append(result.classLines()).append(" class line(s), ")
                .append(result.memberLines()).append(" member line(s)\n");
        out.append("# Structural : ").append(result.injections())
                .append(" inject-interface directive(s) applied by InterfaceInjectionProcessor\n");
        if (result.notes().isEmpty()) {
            out.append("# Notes      : none\n");
        } else {
            out.append("# Notes      : ").append(result.notes().size()).append(" (verbatim below)\n");
            for (String note : result.notes()) {
                out.append("#   ").append(note).append('\n');
            }
        }
        out.append("# ---------------------------------------------------------------------------\n");
        // AccessWidenerBridge already emits its own two-line provenance header.
        out.append(result.text());
        return out.toString();
    }

    /** The lines of a translator result, for the trace. */
    static List<String> describe(Result result) {
        List<String> lines = new ArrayList<>();
        lines.add("resolver=" + result.resolverSource());
        lines.add("lines: " + result.classLines() + " class + " + result.memberLines() + " member = "
                + result.totalLines());
        if (result.classTweaker() || result.injections() > 0) {
            lines.add("classTweaker=" + result.classTweaker() + " inject-interface=" + result.injections()
                    + " (applied at class-load time, not as AT lines)");
        }
        lines.add("index: " + InterfaceInjectionIndex.describe());
        for (String note : result.notes()) {
            lines.add("note: " + note);
        }
        // The transformer is small by construction; printing it verbatim is the difference
        // between "a file was served" and "these exact access changes were requested".
        for (String line : result.text().split("\n")) {
            if (!line.isBlank()) {
                lines.add("at: " + line);
            }
        }
        return lines;
    }
}
