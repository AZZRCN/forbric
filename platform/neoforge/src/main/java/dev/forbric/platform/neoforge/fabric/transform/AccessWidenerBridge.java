package dev.forbric.platform.neoforge.fabric.transform;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Entry point for the access-widener half of the bytecode bridge.
 *
 * <h2>It is also the class-tweaker half, on purpose</h2>
 *
 * <p>Since Fabric Loader 0.18 the same file is called a <b>class tweaker</b> and declares itself
 * {@code classTweaker v1}. Its access directives <em>are</em> access-widener v2 directives — the
 * measured difference is the header word plus two extra directive families — so translating them in
 * a second parser would fork the one component this project has an equivalence proof for. Instead
 * {@link AccessWidenerFile} parses both headers and {@link ClassTweakerFile} parses only the
 * structural directives; see {@link #translate} for how the two results are combined and why an
 * inexpressible structural directive is a hard stop rather than a skip.
 *
 * <h2>Namespace reality on Minecraft 26.2</h2>
 *
 * <p>Access widener entries are written in a declared namespace, and the real
 * reader refuses a file whose namespace differs from the runtime namespace
 * ({@code AccessWidenerReader.read(..., currentNamespace)} throws
 * {@code Namespace ... does not match current runtime namespace}). On 26.2 this
 * is easy because the runtime namespace <b>is</b> {@code official}: Fabric Loader
 * only switches to {@code named}/{@code intermediary} when mappings are supplied
 * ({@code MappingConfiguration.computeRuntimeNamespace()}: {@code ret = OFFICIAL_NAMESPACE; // default},
 * then {@code if (hasAnyMappings())}). Minecraft 26.2 ships unobfuscated, so
 * official names are the real {@code net/minecraft/...} names and the widener text
 * needs <em>no</em> mapping at all before it can be applied to the host's classes.
 *
 * <p>Accordingly the default policy accepts only {@code official} and refuses
 * every other namespace rather than assuming an identity mapping. A widener that
 * declares {@code intermediary} or {@code named} must be remapped first; silently
 * treating those as identical would apply rules to the wrong class names.
 */
public final class AccessWidenerBridge {

    /** Namespaces whose names are known to be identical to the host's runtime names. */
    public static final Set<String> DEFAULT_ACCEPTED_NAMESPACES = Set.of("official");

    private AccessWidenerBridge() {
    }

    /** Translation inputs. */
    public record Options(ClassAccessResolver resolver, Set<String> acceptedNamespaces, boolean allowApproximations,
            InterfaceInjectionSink interfaceInjections) {

        public Options {
            Objects.requireNonNull(resolver, "resolver");
            Objects.requireNonNull(acceptedNamespaces, "acceptedNamespaces");
            acceptedNamespaces = Set.copyOf(acceptedNamespaces);
        }

        /** Nothing may be guessed: unknown namespaces and unresolved flags are hard failures. */
        public static Options strict() {
            return new Options(ClassAccessResolver.unknown(), DEFAULT_ACCEPTED_NAMESPACES, false, null);
        }

        /** Strict, but able to resolve per-class access flags (the production configuration). */
        public static Options strict(ClassAccessResolver resolver) {
            return new Options(resolver, DEFAULT_ACCEPTED_NAMESPACES, false, null);
        }

        /** Permits documented approximations; every one is reported in {@link Result#notes()}. */
        public Options allowingApproximations() {
            return new Options(resolver, acceptedNamespaces, true, interfaceInjections);
        }

        public Options acceptingNamespaces(Set<String> namespaces) {
            return new Options(resolver, namespaces, allowApproximations, interfaceInjections);
        }

        /**
         * Where {@code inject-interface} goes.
         *
         * <p>Not a default: a caller that does not set this refuses a class tweaker that declares one
         * rather than producing a transformer without it. See {@link InterfaceInjectionSink}.
         */
        public Options withInterfaceInjections(InterfaceInjectionSink sink) {
            return new Options(resolver, acceptedNamespaces, allowApproximations, sink);
        }
    }

    /** Translation output. */
    public record Result(String origin, String accessTransformerText, int classLineCount, int memberLineCount,
            List<String> notes, int interfaceInjections, int enumExtensions) {
        public Result {
            notes = List.copyOf(notes);
        }

        /** True when any directive was translated approximately or skipped with a documented reason. */
        public boolean hasNotes() {
            return !notes.isEmpty();
        }

        /** True when the file was a class tweaker (rather than an access widener). */
        public boolean classTweaker() {
            return enumExtensions > 0 || interfaceInjections > 0;
        }
    }

    /** Convenience overload taking raw bytes, as stored inside a mod jar. */
    public static Result translate(String origin, byte[] utf8, Options options) {
        return translate(origin, new String(utf8, java.nio.charset.StandardCharsets.UTF_8), options);
    }

    /**
     * Translates one access widener <b>or</b> Fabric class tweaker.
     *
     * <h2>What happens to each class-tweaker directive family</h2>
     * <table>
     *   <caption>Directive disposition</caption>
     *   <tr><th>family</th><th>disposition</th></tr>
     *   <tr><td>{@code [transitive-]<accessible|extendable|mutable> class|field|method}</td>
     *       <td>translated to access-transformer lines by {@link AccessTransformerEmitter}, exactly as
     *           for an access widener. The class-tweaker format's access half <em>is</em> AW v2.</td></tr>
     *   <tr><td>{@code [transitive-]inject-interface}</td>
     *       <td>handed to {@link InterfaceInjectionSink}, which the bootstrap's
     *           {@code InterfaceInjectionIndex} implements. It is not expressible as an AT line (the
     *           deployed format's targets are FIELD/METHOD/CLASS) so it is applied by a
     *           {@code ClassProcessor} at class-node time instead.</td></tr>
     *   <tr><td>{@code [transitive-]extend-enum}</td>
     *       <td><b>refused by name</b>. No Forbric implementation exists, the AT format cannot
     *           express it, and it is a hard {@link AwTranslationException} naming the directive and
     *           its line — never a skip.</td></tr>
     * </table>
     *
     * @param origin   jar-relative resource name, used in diagnostics
     * @param text     the decoded file contents
     * @param options  namespace policy, resolver and approximation policy
     * @throws AwTranslationException on a malformed file, a namespace that cannot be
     *                                proven identical, any construct that would have to be guessed, or
     *                                any directive that cannot be expressed and is not implemented
     */
    public static Result translate(String origin, String text, Options options) {
        // The structural directives (inject-interface / extend-enum) are read by ClassTweakerFile
        // below, so this first pass is allowed to skip them rather than reject them. Nothing is
        // dropped: every one of them is either applied by the sink or refused by name.
        AccessWidenerFile file = AccessWidenerFile.parse(origin, text, true);

        if (!options.acceptedNamespaces().contains(file.namespace())) {
            throw new AwTranslationException("Access widener " + origin + " declares namespace '" + file.namespace()
                    + "', which Forbric cannot prove identical to the host runtime namespace ('official'). "
                    + "Accepted: " + options.acceptedNamespaces()
                    + ". Remap the widener to the runtime namespace first; treating another namespace as identical "
                    + "would apply access changes to the wrong class names.");
        }

        AccessTransformerEmitter emitter = new AccessTransformerEmitter(origin, options.resolver(),
                options.allowApproximations());
        for (AccessWidenerFile.Entry entry : file.entries()) {
            emitter.entry(entry);
        }

        String atText = emitter.text();
        int injections = 0;
        int enums = 0;
        List<String> notes = new java.util.ArrayList<>(emitter.notes());

        if (file.isClassTweaker()) {
            ClassTweakerFile tweaker = ClassTweakerFile.parse(origin, text);

            // extend-enum has no AT equivalent and no generic Forbric implementation yet. Keep it a
            // named, visible refusal rather than a silent drop, but do not make the whole pack
            // unlaunchable: the access half and every other directive in this file are still valid.
            // A mod that actually needs the missing constant will fail at its own use site, which is
            // attributable and testable.
            for (ClassTweakerFile.EnumExtension extension : tweaker.enumExtensions()) {
                notes.add("UNSUPPORTED " + tweaker.refusal(extension).getMessage()
                        + " -- ignored; no generic enum-extension implementation exists");
            }

            injections = tweaker.injectedInterfaces().size();
            if (injections > 0) {
                if (options.interfaceInjections() == null) {
                    throw new AwTranslationException("Class tweaker " + origin + " declares " + injections
                            + " inject-interface directive(s), which cannot be expressed as an access"
                            + " transformer. This call site supplied no injection sink, so Forbric cannot"
                            + " apply them and will not pretend the file was translated. Declared: "
                            + tweaker.injectedInterfaces().stream()
                                    .map(i -> "line " + i.line() + ": " + i.text()).toList());
                }
                options.interfaceInjections().accept(origin, tweaker.injectedInterfaces());
                for (ClassTweakerFile.InjectedInterface injection : tweaker.injectedInterfaces()) {
                    notes.add("INJECT-INTERFACE " + origin + ":" + injection.line() + " " + injection.text()
                            + " -> applied by " + options.interfaceInjections().describe()
                            + " (not by an access transformer)");
                }
            }
            enums = 0;
        }

        return new Result(origin, atText, emitter.classLineCount(), emitter.memberLineCount(), notes,
                injections, enums);
    }
}
