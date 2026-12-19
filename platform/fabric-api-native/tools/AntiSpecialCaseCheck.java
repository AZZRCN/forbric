package dev.forbric.fabricapi.nativecheck;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * A source-level guard against mod-specific branches in the installed native modules.
 *
 * <p>The rule this enforces is not "never mention a mod". Diagnostic prose and evidence comments
 * are allowed to name the corpus that measured a behaviour. What is forbidden is a mod name or mod
 * id becoming executable policy: an identifier, an exact selector literal, or a string
 * comparison/switch whose purpose is to branch on a mod id.
 *
 * <p>It is deliberately source-based. The built jars are produced from these sources by the same
 * build, and a source scan can tell a Javadoc sentence from code without a decompiler. A negative
 * test (inject a mod-id branch, observe RED, restore, observe GREEN) is recorded under
 * {@code probe/evidence/}.
 *
 * <p>The class has a {@code main} so it can be run on its own. ContractCheck calls {@link #scan}
 * as part of the existing CONTRACT-CHECK gate, so this does not add a tenth acceptance item.
 */
public final class AntiSpecialCaseCheck {

/**
 * Third-party mod ids/names from the measured compatibility corpus, plus the adjacent family
 * named by the takeover note. Matching is case-insensitive and by identifier word, so
 * {@code SodiumRegistrar} and {@code sodium_compat} are both findings.
 */
private static final List<String> KNOWN_MOD_NAMES = List.of(
"sodium",
"lithium",
"c2me",
"iris",
"architectury",
"cyclopscore",
"scalablelux",
"embeddium",
"rubidium",
"indium",
"continuity",
"ferritecore",
"krypton",
"starlight",
"modernfix",
"memoryleakfix",
"noisium");

private static final List<String> COMPARISON_METHODS = List.of(
"equals",
"equalsIgnoreCase",
"startsWith",
"endsWith",
"contains",
"contentEquals",
"matches",
"compareTo",
"compareToIgnoreCase");

private AntiSpecialCaseCheck() {
}

/** One executable mod-specific reference. */
record Finding(String file, int line, String kind, String text) {
String format() {
return file + ":" + line + ": " + kind + ": " + text;
}
}

/** What was actually scanned, so a green result cannot mean "zero files". */
record Result(int javaFiles, int identifiers, int stringLiterals, int branchSites, List<Finding> findings) {
}

private enum Kind {
IDENT, STRING, SYMBOL, NUMBER
}

private record Token(Kind kind, String text, int line) {
}

public static void main(String[] args) throws Exception {
Path source = null;

for (int i = 0; i < args.length; i++) {
switch (args[i]) {
case "--source" -> source = Path.of(args[++i]);
default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
}
}

if (source == null) {
throw new IllegalArgumentException("Usage: AntiSpecialCaseCheck --source <modules-dir>");
}

Result result = scan(source);
System.out.println("ANTI-SPECIAL-CASE-SCAN: source=" + source);
System.out.println("  java sources         : " + result.javaFiles());
System.out.println("  identifiers checked  : " + result.identifiers());
System.out.println("  string literals checked: " + result.stringLiterals());
System.out.println("  branch sites checked : " + result.branchSites());

for (Finding finding : result.findings()) {
System.out.println("  FAIL " + finding.format());
}

if (result.findings().isEmpty()) {
System.out.println("ANTI-SPECIAL-CASE: PASS -- no third-party mod name became executable policy");
return;
}

System.out.println("ANTI-SPECIAL-CASE: FAIL (" + result.findings().size() + " finding(s))");
System.exit(1);
}

/** Scan every {@code .java} file under {@code moduleSourceRoot}. */
public static Result scan(Path moduleSourceRoot) throws IOException {
if (!Files.isDirectory(moduleSourceRoot)) {
throw new IOException("module source root is not a directory: " + moduleSourceRoot);
}

List<Path> sources;
try (var stream = Files.walk(moduleSourceRoot)) {
sources = stream
.filter(Files::isRegularFile)
.filter(p -> p.getFileName().toString().endsWith(".java"))
.sorted(Comparator.comparing(Path::toString))
.toList();
}

List<Finding> findings = new ArrayList<>();
int identifiers = 0;
int strings = 0;
int branches = 0;

for (Path source : sources) {
String text = Files.readString(source, StandardCharsets.UTF_8);
List<Token> tokens = lex(text);
String display = moduleSourceRoot.relativize(source).toString().replace('\\', '/');

for (int i = 0; i < tokens.size(); i++) {
Token token = tokens.get(i);

if (token.kind() == Kind.IDENT) {
identifiers++;
String known = knownWordInIdentifier(token.text());

if (known != null) {
findings.add(new Finding(display, token.line(), "known-mod-identifier",
token.text() + " (names " + known + ")"));
}
} else if (token.kind() == Kind.STRING) {
strings++;
String selector = knownSelector(token.text());

if (selector != null) {
findings.add(new Finding(display, token.line(), "known-mod-selector-literal",
quote(token.text()) + " (names " + selector + ")"));
}
branches++;
String branch = modIdBranchReason(tokens, i);

if (branch != null) {
findings.add(new Finding(display, token.line(), "mod-id-string-branch",
quote(token.text()) + " (" + branch + ")"));
}
}
}
}

return new Result(sources.size(), identifiers, strings, branches, List.copyOf(findings));
}

private static List<Token> lex(String source) {
List<Token> tokens = new ArrayList<>();
int i = 0;
int line = 1;
int n = source.length();

while (i < n) {
char c = source.charAt(i);

if (c == '\n') {
line++;
i++;
continue;
}
if (Character.isWhitespace(c)) {
i++;
continue;
}
if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
i += 2;
while (i < n && source.charAt(i) != '\n') {
i++;
}
continue;
}
if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
i += 2;
while (i + 1 < n && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) {
if (source.charAt(i) == '\n') {
line++;
}
i++;
}
i = Math.min(n, i + 2);
continue;
}
if (c == '"') {
int startLine = line;
int start = i;
i++;
StringBuilder value = new StringBuilder();

while (i < n) {
char ch = source.charAt(i);

if (ch == '"') {
i++;
break;
}
if (ch == '\\' && i + 1 < n) {
char escaped = source.charAt(i + 1);
value.append(switch (escaped) {
case 'n' -> '\n';
case 'r' -> '\r';
case 't' -> '\t';
case 'b' -> '\b';
case 'f' -> '\f';
case '"' -> '"';
case '\\' -> '\\';
default -> escaped;
});
i += 2;
continue;
}
if (ch == '\n') {
line++;
}
value.append(ch);
i++;
}

// A malformed/unterminated source must be visible rather than silently skipped.
if (i == start + 1 || i > n) {
value.append(source, start, i);
}
tokens.add(new Token(Kind.STRING, value.toString(), startLine));
continue;
}
if (c == '\'') {
// Character literals cannot carry a mod id in a useful form, but skipping them
// correctly keeps apostrophes in comments from confusing the token stream.
i++;
while (i < n) {
char ch = source.charAt(i++);

if (ch == '\\' && i < n) {
i++;
} else if (ch == '\'') {
break;
}
}
continue;
}
if (Character.isJavaIdentifierStart(c)) {
int start = i++;
while (i < n && Character.isJavaIdentifierPart(source.charAt(i))) {
i++;
}
tokens.add(new Token(Kind.IDENT, source.substring(start, i), line));
continue;
}
if (Character.isDigit(c)) {
int start = i++;
while (i < n && (Character.isLetterOrDigit(source.charAt(i)) || source.charAt(i) == '_')) {
i++;
}
tokens.add(new Token(Kind.NUMBER, source.substring(start, i), line));
continue;
}

tokens.add(new Token(Kind.SYMBOL, String.valueOf(c), line));
i++;
}

return tokens;
}

private static String knownWordInIdentifier(String identifier) {
// Split camel case before lower-casing, then split underscores/digits/punctuation.
String[] words = identifier.split("(?<=[a-z0-9])(?=[A-Z])|[^A-Za-z0-9]+");

for (String word : words) {
String lower = word.toLowerCase(Locale.ROOT);

if (lower.isEmpty()) {
continue;
}
for (String known : KNOWN_MOD_NAMES) {
if (lower.equals(known)) {
return known;
}
}
}

return null;
}

private static String knownSelector(String literal) {
String lower = literal.trim().toLowerCase(Locale.ROOT);

for (String known : KNOWN_MOD_NAMES) {
if (lower.equals(known) || lower.startsWith(known + ":") || lower.startsWith(known + "/")) {
return known;
}
}
return null;
}

private static boolean looksLikeModId(String token) {
if (token == null) {
return false;
}
String lower = token.toLowerCase(Locale.ROOT);
return lower.replace("_", "").replace("-", "").contains("modid");
}

private static String modIdBranchReason(List<Token> tokens, int literalIndex) {
Token literal = tokens.get(literalIndex);
boolean knownLiteral = knownSelector(literal.text()) != null;

// Forward form: <receiver>.equals("literal"), .startsWith("literal"), ...
if (literalIndex >= 3 && isSymbol(tokens, literalIndex - 1, "(")
&& tokens.get(literalIndex - 2).kind() == Kind.IDENT
&& COMPARISON_METHODS.contains(tokens.get(literalIndex - 2).text())
&& isSymbol(tokens, literalIndex - 3, ".")) {
String receiver = receiverIdentifier(tokens, literalIndex - 4);

if (knownLiteral || looksLikeModId(receiver) || nearbyModId(tokens, literalIndex, 12)) {
return "comparison on a mod-id value" + (receiver == null ? "" : " (" + receiver + ")");
}
}

// Reverse form: "literal".equals(modId)
if (literalIndex + 3 < tokens.size()
&& isSymbol(tokens, literalIndex + 1, ".")
&& tokens.get(literalIndex + 2).kind() == Kind.IDENT
&& COMPARISON_METHODS.contains(tokens.get(literalIndex + 2).text())
&& isSymbol(tokens, literalIndex + 3, "(")) {
String argument = receiverIdentifier(tokens, literalIndex + 4);

if (knownLiteral || looksLikeModId(argument) || nearbyModId(tokens, literalIndex, 12)) {
return "comparison on a mod-id value" + (argument == null ? "" : " (" + argument + ")");
}
}

// String switch: switch (modId) { case "literal": ... }.
int previous = previousNonSymbol(tokens, literalIndex - 1);

if (previous >= 0 && tokens.get(previous).kind() == Kind.IDENT
&& tokens.get(previous).text().equals("case")) {
for (int j = previous - 1; j >= Math.max(0, previous - 120); j--) {
if (tokens.get(j).kind() == Kind.IDENT && tokens.get(j).text().equals("switch")) {
for (int k = j + 1; k < previous; k++) {
if (tokens.get(k).kind() == Kind.IDENT && looksLikeModId(tokens.get(k).text())) {
return "switch on a mod-id value";
}
}
break;
}
}

if (knownLiteral) {
return "string switch case is a known mod id";
}
}

return null;
}

private static boolean nearbyModId(List<Token> tokens, int index, int radius) {
int from = Math.max(0, index - radius);
int to = Math.min(tokens.size(), index + radius + 1);

for (int i = from; i < to; i++) {
if (tokens.get(i).kind() == Kind.IDENT && looksLikeModId(tokens.get(i).text())) {
return true;
}
}
return false;
}

private static String receiverIdentifier(List<Token> tokens, int index) {
int i = index;

while (i >= 0 && (tokens.get(i).kind() == Kind.IDENT || isSymbol(tokens, i, ".")
|| isSymbol(tokens, i, ")") || isSymbol(tokens, i, "("))) {
if (tokens.get(i).kind() == Kind.IDENT) {
return tokens.get(i).text();
}
i--;
}
return null;
}

private static boolean isSymbol(List<Token> tokens, int index, String text) {
return index >= 0 && index < tokens.size() && tokens.get(index).kind() == Kind.SYMBOL
&& tokens.get(index).text().equals(text);
}

private static int previousNonSymbol(List<Token> tokens, int index) {
for (int i = index; i >= 0; i--) {
if (tokens.get(i).kind() != Kind.SYMBOL) {
return i;
}
}
return -1;
}

private static String quote(String text) {
return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
}
}