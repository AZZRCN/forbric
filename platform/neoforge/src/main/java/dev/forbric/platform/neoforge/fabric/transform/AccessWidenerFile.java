package dev.forbric.platform.neoforge.fabric.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A parsed Fabric access widener file.
 *
 * <p>The grammar here is a <b>deliberate re-implementation</b> of
 * {@code net.fabricmc.accesswidener.AccessWidenerReader} (the library Fabric
 * Loader uses, checked out read-only at {@code E:\forbric\access-widener}) so
 * that Forbric can consume wideners without taking a dependency on it. Every
 * rejection rule below mirrors that reader, because accepting something the real
 * loader rejects would make Forbric accept mods that cannot work anywhere, and
 * rejecting something it accepts would make Forbric refuse working mods.
 *
 * <p>Grammar ({@code access-widener/src/main/java/net/fabricmc/accesswidener/AccessWidenerReader.java}):
 *
 * <pre>
 *   accessWidener &lt;v1|v2&gt; &lt;namespace&gt;
 *   [transitive-]&lt;accessible|extendable|mutable&gt; class  &lt;owner&gt;
 *   [transitive-]&lt;accessible|extendable|mutable&gt; field  &lt;owner&gt; &lt;name&gt; &lt;desc&gt;
 *   [transitive-]&lt;accessible|extendable|mutable&gt; method &lt;owner&gt; &lt;name&gt; &lt;desc&gt;
 * </pre>
 *
 * <h2>classTweaker v1, added here rather than in a second parser</h2>
 *
 * <p>Since Fabric Loader 0.18 / Loom 1.12 the same file is called a <b>class tweaker</b> and
 * declares itself with a different header:
 *
 * <pre>
 *   classTweaker v1 official
 *   [transitive-]&lt;accessible|extendable|mutable&gt; class|field|method ...   (identical to AW v2)
 *   [transitive-]inject-interface  &lt;target&gt; &lt;interface[signature]&gt;
 *   [transitive-]extend-enum       &lt;enumClass&gt; &lt;constantName&gt;
 * </pre>
 *
 * <p>Measured against the deployed library
 * ({@code net.fabricmc:class-tweaker:0.3.0-beta.2}, the one Fabric Loader 11.0.16 calls through
 * {@code ClassTweakerReader}), the two formats differ in exactly four ways and no more:
 *
 * <ol>
 *   <li>the header word ({@code classTweaker} rather than {@code accessWidener});</li>
 *   <li>{@code classTweaker} only has {@code v1}, and that version behaves like AW {@code v2}
 *       (tab-or-space delimiters, {@code transitive-} allowed, no V1-style trimming);</li>
 *   <li>two additional directive families exist, {@code inject-interface} and
 *       {@code extend-enum} (plus their {@code transitive-} forms);</li>
 *   <li>entry tokens may be quoted, and a quoted token may contain spaces.</li>
 * </ol>
 *
 * <p>Because (1)-(3) is all of it, the access half is parsed here, by the code
 * {@link AccessTransformerEmitter} already consumes. This class therefore represents a class
 * tweaker's <b>access</b> directives only; the two structural families are parsed by
 * {@link ClassTweakerFile}, which refuses them or hands them to the injection path. Splitting them
 * is what keeps this record's {@code Entry} sealed over the three operations that have an access
 * transformer equivalent.
 *
 * <p>Difference (4) is parsed only to the extent that it cannot change the meaning of a real file:
 * entries are still split on {@code [ \t]+}, but a quoted token is unquoted first. That is safe
 * because a quoted token containing a space can only ever appear in a directive family this class
 * does not accept; the stricter AW-v2 reading of a class-tweaker file is therefore impossible to
 * reach by accident. Quoting is fully validated for the two structural families in
 * {@link ClassTweakerFile}.
 */
public record AccessWidenerFile(int version, String namespace, List<Entry> entries, Format format) {

    /** Format version 1: {@code \s+} delimiters, no {@code transitive-} prefix. */
    public static final int V1 = 1;
    /** Format version 2: {@code [ \t]+} delimiters, allows the {@code transitive-} prefix. */
    public static final int V2 = 2;

    /**
     * The class-tweaker format. It has one version, and that version's access half is AW v2's.
     *
     * <p>The numeric version is {@link #V2} on purpose: the deployed reader routes
     * {@code classTweaker v1} through the same version check as {@code accessWidener v2}
     * ({@code ClassTweakerReaderImpl.readVersion} maps {@code "v1"} to {@code AW_V1=1} only after the
     * header word decided the family), so anything that branches on the number alone keeps working.
     */
    public static final int CT_V1 = V2;

    /** Which header a file used. */
    public enum Format {
        /** {@code accessWidener v1} / {@code accessWidener v2}. */
        ACCESS_WIDENER,
        /** {@code classTweaker v1}. */
        CLASS_TWEAKER
    }

    public boolean isClassTweaker() {
        return format == Format.CLASS_TWEAKER;
    }

    private static final Pattern V1_DELIMITER = Pattern.compile("\\s+");
    private static final Pattern V2_DELIMITER = Pattern.compile("[ \\t]+");
    private static final String TRANSITIVE_PREFIX = "transitive-";

    public AccessWidenerFile {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(format, "format");
        entries = List.copyOf(entries);
    }

    /** One widener directive. */
    public sealed interface Entry permits ClassEntry, FieldEntry, MethodEntry {
        Access access();

        /** Whether the directive used the v2 {@code transitive-} prefix. */
        boolean transitive();

        /** The owner class, in class-file internal form ({@code a/b/C}). */
        String owner();

        /** The source line, for diagnostics. */
        int line();

        /** The original directive text, for diagnostics. */
        String text();
    }

    /** {@code <access> class <owner>}. */
    public record ClassEntry(Access access, boolean transitive, String owner, int line, String text) implements Entry {}

    /** {@code <access> field <owner> <name> <desc>}. */
    public record FieldEntry(Access access, boolean transitive, String owner, String name, String descriptor, int line,
            String text) implements Entry {}

    /** {@code <access> method <owner> <name> <desc>}. */
    public record MethodEntry(Access access, boolean transitive, String owner, String name, String descriptor, int line,
            String text) implements Entry {}

    /** The three Fabric access operations. */
    public enum Access {
        ACCESSIBLE,
        EXTENDABLE,
        MUTABLE
    }

    /**
     * Parses an access widener.
     *
     * @param origin human-readable source, used only in error messages
     * @param text   the file contents (UTF-8 already decoded, as the real reader does)
     * @throws AwTranslationException if the file does not parse
     */
    public static AccessWidenerFile parse(String origin, String text) {
        return parse(origin, text, false);
    }

    /**
     * Parses an access widener, optionally ignoring a class tweaker's structural directives.
     *
     * @param skipStructural when {@code true}, a {@code classTweaker} file's
     *                       {@code inject-interface} / {@code extend-enum} lines are skipped instead
     *                       of rejected. <b>Only</b> {@code AccessWidenerBridge} passes {@code true},
     *                       because it is the one caller that reads the same bytes a second time with
     *                       {@link ClassTweakerFile}, so nothing is dropped: the structural
     *                       directives are applied or refused there. Every other caller gets the
     *                       strict reading, which cannot silently lose a directive.
     */
    public static AccessWidenerFile parse(String origin, String text, boolean skipStructural) {
        String[] lines = text.split("\r\n|\n|\r", -1);
        if (lines.length == 0) {
            throw new AwTranslationException("Access widener " + origin + " is empty");
        }

        Header header = parseHeader(origin, lines[0]);
        List<Entry> entries = new ArrayList<>();
        int lineNumber = 0;
        Pattern delimiter = header.version() < V2 ? V1_DELIMITER : V2_DELIMITER;

        for (int i = 1; i < lines.length; i++) {
            lineNumber = i + 1;
            String line = handleComment(header.version(), lines[i]);

            if (line.isEmpty()) {
                continue;
            }
            if (Character.isWhitespace(line.codePointAt(0))) {
                throw error(origin, lineNumber, "Leading whitespace is not allowed");
            }

            String[] tokens = splitTokens(origin, lineNumber, delimiter, line);
            String accessToken = tokens[0];
            boolean transitive = false;

            if (header.version() >= V2 && accessToken.startsWith(TRANSITIVE_PREFIX)) {
                accessToken = accessToken.substring(TRANSITIVE_PREFIX.length());
                transitive = true;
            }

            if (header.format() == Format.CLASS_TWEAKER && !isAccessDirective(accessToken)) {
                // A structural directive of the class-tweaker format. It is deliberately NOT handled
                // here: ClassTweakerFile parses and reports it, reading the same bytes, and the bridge
                // is the only caller allowed to rely on that (skipStructural). Falling through to
                // readAccessType would report it as "Unknown access type", which is true of this class
                // and misleading about the file.
                if (skipStructural) {
                    continue;
                }
                throw error(origin, lineNumber, "Directive '" + tokens[0] + "' is a class-tweaker"
                        + " structural directive and has no access-widener form; it is parsed by"
                        + " ClassTweakerFile, not here");
            }

            Access access = readAccessType(origin, lineNumber, accessToken);

            if (tokens.length < 2) {
                throw error(origin, lineNumber, "Expected <class|field|method> following " + tokens[0]);
            }

            switch (tokens[1]) {
                case "class" -> {
                    if (tokens.length != 3) {
                        throw error(origin, lineNumber, "Expected (<access> class <className>) got (" + line + ")");
                    }
                    validateClassName(origin, lineNumber, tokens[2]);
                    entries.add(new ClassEntry(access, transitive, tokens[2], lineNumber, line));
                }
                case "field" -> {
                    if (tokens.length != 5) {
                        throw error(origin, lineNumber,
                                "Expected (<access> field <className> <fieldName> <fieldDesc>) got (" + line + ")");
                    }
                    validateClassName(origin, lineNumber, tokens[2]);
                    entries.add(new FieldEntry(access, transitive, tokens[2], tokens[3], tokens[4], lineNumber, line));
                }
                case "method" -> {
                    if (tokens.length != 5) {
                        throw error(origin, lineNumber,
                                "Expected (<access> method <className> <methodName> <methodDesc>) got (" + line + ")");
                    }
                    validateClassName(origin, lineNumber, tokens[2]);
                    entries.add(new MethodEntry(access, transitive, tokens[2], tokens[3], tokens[4], lineNumber, line));
                }
                default -> throw error(origin, lineNumber, "Unsupported type: '" + tokens[1] + "'");
            }
        }

        return new AccessWidenerFile(header.version(), header.namespace(), entries, header.format());
    }

    /** The parsed header. */
    public record Header(int version, String namespace, Format format) {}

    /**
     * Parses only the first line.
     *
     * <p>For {@code accessWidener} this matches {@code AccessWidenerReader.readHeader} exactly,
     * including its lack of trimming. For {@code classTweaker} it matches
     * {@code ClassTweakerReaderImpl}: same {@code \s+} split, same three tokens, and the same two
     * accepted version words, which is why {@code v1} maps to {@link #CT_V1}.
     */
    public static Header parseHeader(String origin, String headerLine) {
        String[] header = headerLine.split("\\s+");

        if (header.length != 3) {
            throw new AwTranslationException("Access widener " + origin
                    + " has an invalid header. Expected 'accessWidener <version> <namespace>' or"
                    + " 'classTweaker <version> <namespace>', got: " + headerLine);
        }

        Format format = switch (header[0]) {
            case "accessWidener" -> Format.ACCESS_WIDENER;
            case "classTweaker" -> Format.CLASS_TWEAKER;
            default -> throw new AwTranslationException("Access widener " + origin
                    + " has an invalid header. Expected: 'accessWidener <version> <namespace>', got: "
                    + headerLine);
        };

        if (format == Format.CLASS_TWEAKER) {
            // Fabric's current reader accepts classTweaker v1 and v2. Their access half is the
            // same AW-v2 grammar; v2 adds/permits the newer structural directives, which
            // ClassTweakerFile parses separately. Treating them as the same numeric CT_V1 is
            // therefore exact for the access half and does not guess at structure.
            if (!header[1].equals("v1") && !header[1].equals("v2")) {
                throw new AwTranslationException("Class tweaker " + origin
                        + " uses unsupported class-tweaker format version: " + header[1]);
            }
            return new Header(CT_V1, header[2], format);
        }

        int version = switch (header[1]) {
            case "v1" -> V1;
            case "v2" -> V2;
            default -> throw new AwTranslationException(
                    "Access widener " + origin + " uses unsupported format version: " + header[1]);
        };

        return new Header(version, header[2], format);
    }

    /** The three access operations, by their directive word. */
    private static boolean isAccessDirective(String token) {
        return token.equals("accessible") || token.equals("extendable") || token.equals("mutable");
    }

    /**
     * Splits one directive line into tokens, honouring the reader's quoted-token alternative.
     *
     * <p>The reader's separator token is
     * {@code [^\s"']+|"([^"]*)"|'([^']*)'} — i.e. a token is either a run of non-quote non-space
     * characters or a single- or double-quoted run that may contain spaces. Because a quoted token
     * can contain {@code [ \t]}, splitting naively on whitespace would mis-split such a line, so the
     * quoted alternative is applied here and neighbouring separators are skipped. The unquoted path
     * is deliberately left to {@link Pattern#split}, so that the AW-v2 behaviour the emitter was
     * measured against is unchanged for every file that has no quotes.
     */
    static String[] splitTokens(String origin, int lineNumber, Pattern delimiter, String line) {
        if (line.indexOf('"') < 0 && line.indexOf('\'') < 0) {
            return delimiter.split(line);
        }

        List<String> tokens = new ArrayList<>();
        int i = 0;
        int n = line.length();
        while (i < n) {
            char c = line.charAt(i);
            if (c == ' ' || c == '\t') {
                i++;
                continue;
            }
            if (c == '"' || c == '\'') {
                int end = line.indexOf(c, i + 1);
                if (end < 0) {
                    throw error(origin, lineNumber, "Unterminated quoted token starting at index " + i);
                }
                tokens.add(line.substring(i + 1, end));
                i = end + 1;
                continue;
            }
            int start = i;
            while (i < n && line.charAt(i) != ' ' && line.charAt(i) != '\t') {
                i++;
            }
            tokens.add(line.substring(start, i));
        }
        return tokens.toArray(new String[0]);
    }

    static String handleComment(int version, String line) {
        int commentPos = line.indexOf('#');

        if (commentPos >= 0) {
            line = line.substring(0, commentPos);

            // In V1 the real reader trimmed, which is why leading whitespace is tolerated before V1 comments only.
            if (version <= V1) {
                line = line.trim();
            }
        }

        return line;
    }

    private static Access readAccessType(String origin, int line, String access) {
        return switch (access.toLowerCase(Locale.ROOT)) {
            case "accessible" -> Access.ACCESSIBLE;
            case "extendable" -> Access.EXTENDABLE;
            case "mutable" -> Access.MUTABLE;
            default -> throw error(origin, line, "Unknown access type: " + access);
        };
    }

    private static void validateClassName(String origin, int line, String className) {
        if (className.indexOf('.') >= 0) {
            throw error(origin, line,
                    "Class-names must be specified as a/b/C, not a.b.C, but found: " + className);
        }
    }

    private static AwTranslationException error(String origin, int line, String message) {
        return new AwTranslationException("Access widener " + origin + ":" + line + ": " + message);
    }
}
