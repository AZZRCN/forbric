package dev.forbric.platform.neoforge.fabric.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The two <b>structural</b> directive families a Fabric class tweaker can carry, and the reason each
 * one either has a Forbric implementation or is refused by name.
 *
 * <h2>What this class is not</h2>
 *
 * <p>It is not a second access-widener parser. The access directives of a {@code classTweaker v1}
 * file are parsed by {@link AccessWidenerFile}, which the measured
 * {@link AccessTransformerEmitter} already consumes; see that class for the four measured
 * differences between the two formats. This class reads the same bytes a second time and keeps only
 * the directives {@code AccessWidenerFile.Entry} cannot represent.
 *
 * <h2>Why the split is forced, not chosen</h2>
 *
 * <p>The three access operations become lines in an access transformer, a text file FML reads while
 * it builds the class-processor set. An interface injection is not a line and cannot be one: it
 * changes a class's {@code interfaces} array, it changes that class's generic {@code Signature},
 * and it must add an {@code InnerClasses} entry for the injected interface when that interface is a
 * nested class. A second mechanism is therefore required for it, and it lives in
 * {@code dev.forbric.bootstrap.InterfaceInjectionIndex} /
 * {@code dev.forbric.bootstrap.InterfaceInjectionProcessor} — a {@code ClassProcessor} that rewrites
 * the same un-mixed {@code ClassNode} Mixin is about to be handed.
 *
 * <h2>The directive ledger, as measured on the deployed artifacts</h2>
 *
 * <p>{@code classTweaker v1} has exactly two non-access families ({@code ClassTweakerReaderImpl},
 * read with {@code javap -c -constants} on {@code net.fabricmc:class-tweaker:0.3.0-beta.2}):
 *
 * <table>
 *   <caption>Structural directives</caption>
 *   <tr><th>directive</th><th>meaning</th><th>expressible as an access transformer?</th></tr>
 *   <tr>
 *     <td>{@code [transitive-]inject-interface <target> <interface[signature]>}</td>
 *     <td>add {@code interface} to {@code target}'s {@code interfaces} array at class-load time</td>
 *     <td><b>No.</b> {@code net.neoforged.accesstransformer.TargetType} (at-parser 11.0.2) is
 *         {@code FIELD, METHOD, CLASS} — the deployed AT format has no target that can name a
 *         super-interface. Implemented instead by the injection processor.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code [transitive-]extend-enum <enumClass> <constantName>}</td>
 *     <td>append a synthetic constant to an existing enum</td>
 *     <td><b>No</b>, and not implemented either. There is no AT target for it, and
 *         {@code EnumExtensionClassVisitor} synthesises a new {@code <clinit>} plus a
 *         {@code StubEnumConstant} attribute — behaviour with no Forbric equivalent today. It is
 *         <b>refused by name</b>, with the directive text and line number, and the refusal is a hard
 *         stop rather than a skip.</td>
 *   </tr>
 * </table>
 *
 * <p>{@code extend-enum} does not occur in any of the 46 module class tweakers of the deployed
 * Fabric API bundle, nor in any mod jar in {@code E:\MC}; the refusal is nonetheless implemented
 * rather than assumed unreachable, because a silently dropped enum constant is exactly the class of
 * lie this project refuses.
 */
public record ClassTweakerFile(String namespace, List<InjectedInterface> injectedInterfaces,
        List<EnumExtension> enumExtensions) {

    private static final Pattern DELIMITER = Pattern.compile("[ \\t]+");
    private static final String TRANSITIVE_PREFIX = "transitive-";

    public ClassTweakerFile {
        Objects.requireNonNull(namespace, "namespace");
        injectedInterfaces = List.copyOf(injectedInterfaces);
        enumExtensions = List.copyOf(enumExtensions);
    }

    /**
     * {@code [transitive-]inject-interface <target> <interface[signature]>}.
     *
     * @param target           the class receiving the interface, internal form ({@code a/b/C})
     * @param interfaceName    the interface being added, internal form
     * @param interfaceSignature the generic signature of the interface when the entry supplied one
     *                         (the reader accepts {@code Lpkg/Name<TS;>;} as well as a bare name),
     *                         otherwise {@code null}
     * @param transitive       whether the directive used the {@code transitive-} prefix. It is
     *                         recorded rather than used: Forbric applies <em>every</em> injection the
     *                         mod declares, because a target class is a game class and there is no
     *                         downstream Fabric mod whose compile-time view could differ
     */
    public record InjectedInterface(String target, String interfaceName, String interfaceSignature,
            boolean transitive, int line, String text) {}

    /** {@code [transitive-]extend-enum <enumClass> <constantName>}. Never applied; refused by name. */
    public record EnumExtension(String enumClass, String constant, boolean transitive, int line, String text) {}

    /**
     * Parses the structural directives of a class tweaker.
     *
     * @param origin human-readable source, used only in error messages
     * @param text   the file contents
     * @throws AwTranslationException if the file is not a {@code classTweaker v1} file, or a
     *                                structural directive is malformed
     */
    public static ClassTweakerFile parse(String origin, String text) {
        String[] lines = text.split("\r\n|\n|\r", -1);
        if (lines.length == 0) {
            throw new AwTranslationException("Class tweaker " + origin + " is empty");
        }

        AccessWidenerFile.Header header = AccessWidenerFile.parseHeader(origin, lines[0]);
        if (header.format() != AccessWidenerFile.Format.CLASS_TWEAKER) {
            // An access widener has no structural directives at all, so an empty result is the
            // honest answer and the caller keeps using the access path alone.
            return new ClassTweakerFile(header.namespace(), List.of(), List.of());
        }

        List<InjectedInterface> injections = new ArrayList<>();
        List<EnumExtension> extensions = new ArrayList<>();
        int version = header.version();

        for (int i = 1; i < lines.length; i++) {
            int lineNumber = i + 1;
            String line = AccessWidenerFile.handleComment(version, lines[i]);
            if (line.isEmpty()) {
                continue;
            }
            if (Character.isWhitespace(line.codePointAt(0))) {
                throw new AwTranslationException("Class tweaker " + origin + ":" + lineNumber
                        + ": Leading whitespace is not allowed");
            }

            String[] tokens = AccessWidenerFile.splitTokens(origin, lineNumber, DELIMITER, line);
            String head = tokens[0];
            boolean transitive = false;
            if (head.startsWith(TRANSITIVE_PREFIX)) {
                head = head.substring(TRANSITIVE_PREFIX.length());
                transitive = true;
            }

            switch (head) {
                case "inject-interface" -> {
                    if (tokens.length != 3) {
                        throw new AwTranslationException("Class tweaker " + origin + ":" + lineNumber
                                + ": Expected (inject-interface <className> <interfaceName>) got (" + line + ")");
                    }
                    validateClassName(origin, lineNumber, tokens[1]);
                    // The interface token is validated by recovering its raw type; a token whose raw
                    // type is dotted (a.b.C) is rejected there, because the class file form is a/b/C.
                    SplitSignature split = splitSignature(origin, lineNumber, tokens[2]);
                    validateClassName(origin, lineNumber, split.rawType());
                    injections.add(new InjectedInterface(tokens[1], split.rawType(), split.signature(),
                            transitive, lineNumber, line));
                }
                case "extend-enum" -> {
                    if (tokens.length != 3) {
                        throw new AwTranslationException("Class tweaker " + origin + ":" + lineNumber
                                + ": Expected (extend-enum <className> <constantName>) got (" + line + ")");
                    }
                    validateClassName(origin, lineNumber, tokens[1]);
                    extensions.add(new EnumExtension(tokens[1], tokens[2], transitive, lineNumber, line));
                }
                default -> {
                    // An access directive. AccessWidenerFile owns it; this pass must agree that it is
                    // one rather than invent a third category, so anything that is not one of the
                    // three words is rejected here too instead of being ignored.
                    if (!head.equals("accessible") && !head.equals("extendable") && !head.equals("mutable")) {
                        throw new AwTranslationException("Class tweaker " + origin + ":" + lineNumber
                                + ": Unknown directive '" + tokens[0] + "'");
                    }
                }
            }
        }

        return new ClassTweakerFile(header.namespace(), injections, extensions);
    }

    /**
     * Splits a class-tweaker interface token into the interface's <b>internal name</b> and its
     * generic signature.
     *
     * <p>The deployed reader ({@code InjectedInterfaceImpl}, read with {@code javap -c}) treats the
     * token two ways: with no {@code '<'} it is taken verbatim as the interface name and
     * {@code getInterfaceSignature()} wraps it in {@code L...;}; with a {@code '<'} the whole token
     * is parsed as the body of a class type signature ({@code "L" + token + ";"} through an ASM
     * {@code SignatureReader}) and the name is whatever that visitor's raw-type builder collected.
     *
     * <p>Both halves matter and neither is optional. The name is what goes into the class's
     * {@code interfaces} array — putting {@code FabricModel<TS;>} there, as a first version of this
     * method did, produces a class file naming an interface that does not exist, and the failure
     * surfaces as {@code NoClassDefFoundError: net/fabricmc/.../FabricModel&lt;TS;&gt;} at load time.
     * The signature is what has to be appended to the target's {@code Signature} attribute.
     *
     * <p>The parsing is delegated to ASM's own {@code SignatureReader} rather than re-implemented,
     * because the reader being matched is Fabric's and it uses ASM's.
     */
    private static SplitSignature splitSignature(String origin, int line, String token) {
        if (token.indexOf('<') < 0) {
            return new SplitSignature(token, "L" + token + ";");
        }
        RawType raw = new RawType();
        try {
            new org.objectweb.asm.signature.SignatureReader("L" + token + ";").accept(raw);
        } catch (RuntimeException e) {
            throw new AwTranslationException("Class tweaker " + origin + ":" + line
                    + ": interface token '" + token + "' is not a class type signature: " + e);
        }
        if (raw.built == null || raw.built.isEmpty()) {
            throw new AwTranslationException("Class tweaker " + origin + ":" + line
                    + ": interface token '" + token + "' has type arguments but its raw type could not be"
                    + " recovered with ASM's SignatureReader");
        }
        return new SplitSignature(raw.built, "L" + token + ";");
    }

    /** ASM visitor that recovers the raw internal name from a class type signature. */
    private static final class RawType extends org.objectweb.asm.signature.SignatureVisitor {
        private final StringBuilder collecting = new StringBuilder();
        private String built;

        RawType() {
            super(org.objectweb.asm.Opcodes.ASM9);
        }

        @Override
        public void visitClassType(String name) {
            collecting.setLength(0);
            collecting.append(name);
        }

        @Override
        public void visitEnd() {
            built = collecting.toString();
        }
    }

    private record SplitSignature(String rawType, String signature) {}

    private static void validateClassName(String origin, int line, String className) {
        if (className.indexOf('.') >= 0) {
            throw new AwTranslationException("Class tweaker " + origin + ":" + line
                    + ": Class-names must be specified as a/b/C, not a.b.C, but found: " + className);
        }
    }

    /**
     * The refusal for one {@code extend-enum} directive, naming the directive and its line.
     *
     * <p>Returned rather than thrown so that a caller can enumerate <em>every</em> inexpressible
     * directive in one report instead of stopping at the first. Both callers treat a non-empty list
     * as fatal; see {@code AccessWidenerBridge.translate}, which throws with all of them.
     */
    public AwTranslationException refusal(EnumExtension extension) {
        return new AwTranslationException("Class tweaker directive '" + text(extension)
                + "' cannot be expressed as a NeoForge access transformer and Forbric does not"
                + " implement it: extend-enum synthesises a new enum constant (and a <clinit> entry for"
                + " it), which has no access-transformer equivalent — the deployed AT format"
                + " (accesstransformers 11.0.2) has only FIELD, METHOD and CLASS targets, all of which"
                + " modify access flags of existing members. Forbric refuses rather than dropping the"
                + " constant, because a silently missing enum constant is a wrong answer, not a"
                + " narrower one.");
    }

    private static String text(EnumExtension extension) {
        return "line " + extension.line() + ": " + extension.text();
    }
}
