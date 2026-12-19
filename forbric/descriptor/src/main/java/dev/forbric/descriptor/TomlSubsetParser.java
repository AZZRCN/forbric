package dev.forbric.descriptor;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 为 {@code mods.toml} / {@code neoforge.mods.toml} 家族量身定做的<b>有界 TOML 子集解析器</b>。
 *
 * <p>存在理由：本工程要求零外部依赖（无 TOML 库可用），而元数据解析又绝不能猜。
 * 因此这里实现的不是"简化版 TOML"，而是一份<b>显式契约</b>：凡是契约内的构造都能被精确解析，
 * 凡是契约外的构造一律抛 {@link TomlParseException}，消息里带文件、行号与构造名。
 *
 * <h2>支持的子集</h2>
 * <ul>
 *   <li>注释：{@code #} 到行尾；只有出现在字符串外部时才当注释</li>
 *   <li>裸键 {@code [A-Za-z0-9_-]+}、引号键（{@code "k"} / {@code 'k'}）</li>
 *   <li>{@code key = value} 赋值；值类型：字符串、整数、布尔、数组</li>
 *   <li>基本字符串 {@code "..."}（含引号、反斜杠、\b \f \n \r \t，以及
 *       Unicode 转义：反斜杠 u 加 4 位十六进制 / 反斜杠 U 加 8 位十六进制）</li>
 *   <li>字面字符串 {@code '...'}（无转义）</li>
 *   <li>多行基本字符串 {@code """..."""} 与多行字面字符串 {@code '''...'''}（含紧随开定界符的换行裁剪）</li>
 *   <li>数组 {@code [v, v,]}：允许跨行、允许尾逗号、允许元素为嵌套数组；元素不可为表</li>
 *   <li>表头 {@code [a]}、{@code [a.b]}（点分表名，段可用裸键或引号键）</li>
 *   <li>数组表 {@code [[a]]}、{@code [[dependencies.<modid>]]}（按 TOML 语义追加元素）</li>
 *   <li>整数：十进制、{@code 0x} / {@code 0o} / {@code 0b}、下划线分隔；拒绝前导零</li>
 * </ul>
 *
 * <h2>明确拒绝（响亮失败）</h2>
 * <ul>
 *   <li>{@code inline-table}：{@code { k = v }}，包括数组元素里的内联表</li>
 *   <li>{@code float-literal}：{@code 1.5}、{@code 1e3}、{@code inf}、{@code nan}</li>
 *   <li>{@code datetime-literal}：{@code 1979-05-27}、{@code 07:32:00} 等</li>
 *   <li>{@code dotted-key}：赋值语句里的点分键 {@code a.b = v}</li>
 *   <li>{@code line-ending-backslash}：多行基本字符串的行尾反斜杠续行</li>
 *   <li>未知转义 {@code unknown-escape}、未闭合字符串 {@code unterminated-string}、
 *       重复键 {@code duplicate-key}、重复表 {@code table-redefinition}、
 *       数组语法错误 {@code malformed-array}、表头语法错误 {@code malformed-table-header} 等</li>
 * </ul>
 *
 * <h2>失败策略</h2>
 * <p><b>全有或全无</b>：一旦遇到上述任一构造，解析立即终止并抛出 {@link TomlParseException}，
 * 不返回任何部分结果。调用方（{@link ModsTomlParser}、{@link DescriptorLoader}）把它转成
 * {@link Problem}，因此批量扫描会得到"这个文件不可解析"的明确结论，而不是一个看起来正常、
 * 实际少了依赖项的 {@link UnifiedModDescriptor}。
 *
 * <p>反向保证同样重要：本子集覆盖了工作区内 {@code E:\forbric} 全部 26 个真实的
 * {@code mods.toml} / {@code neoforge.mods.toml}（见 {@code DescriptorCheck} 的实测计数）。
 */
public final class TomlSubsetParser {

    /** 数组表在模型中的表示：{@code Arr} 的元素是 {@link TomlValue.Table}。 */
    private static final Pattern DATE_LIKE =
            Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}.*");
    private static final Pattern FLOAT_SPECIAL =
            Pattern.compile("[+-]?(inf|nan)");

    private final String src;
    private final String path;
    private final TomlValue.Table root = TomlValue.Table.newTable();

    private int pos;
    private int line = 1;
    private TomlValue.Table current;

    private TomlSubsetParser(String src, String sourcePath) {
        this.src = src == null ? "" : src;
        this.path = sourcePath == null ? "" : sourcePath;
        this.current = root;
    }

    /**
     * 解析整个文档。
     *
     * @param text       TOML 文本（UTF-8 已解码）
     * @param sourcePath 用于错误消息的文件路径
     * @return 根表
     * @throws TomlParseException 输入使用了子集之外的构造或存在语法错误
     */
    public static TomlValue.Table parse(String text, String sourcePath) {
        return new TomlSubsetParser(text, sourcePath).run();
    }

    private TomlValue.Table run() {
        if (!src.isEmpty() && src.charAt(0) == '\uFEFF') {
            pos = 1;
        }
        while (true) {
            skipTrivia();
            if (eof()) {
                break;
            }
            if (peek() == '[') {
                parseHeader();
            } else {
                parseAssignment();
            }
            endOfStatement();
        }
        return root;
    }

    // ------------------------------------------------------------------ 语句

    private void parseHeader() {
        int headerLine = line;
        take();
        boolean arrayOfTables = false;
        if (peek() == '[') {
            arrayOfTables = true;
            take();
        }
        skipSpaceAndTab();
        if (peek() == ']') {
            throw error("malformed-table-header", headerLine, "表头为空");
        }
        List<String> segments = parseDottedPath();
        skipSpaceAndTab();
        expect(']', "malformed-table-header", "表头缺少 ']'");
        if (arrayOfTables) {
            expect(']', "malformed-array-table-header", "数组表头缺少第二个 ']'");
        }
        current = resolveTable(segments, arrayOfTables, headerLine);
    }

    private void parseAssignment() {
        int keyLine = line;
        String key = parseKeySegment();
        skipSpaceAndTab();
        if (peek() == '.') {
            throw error("dotted-key", line,
                    "赋值语句中的点分键不在支持子集内（裸键只允许 A-Za-z0-9_-；请改用 [table] 表头 + 裸键，"
                            + "或对键加引号）");
        }
        expect('=', "malformed-assignment", "键 '" + key + "' 后缺少 '='");
        skipSpaceAndTab();
        TomlValue value = parseValue();
        if (current.has(key)) {
            throw error("duplicate-key", keyLine, "键 '" + key + "' 在同一表内被重复赋值");
        }
        current.set(key, value);
    }

    private void endOfStatement() {
        skipSpaceAndTab();
        if (peek() == '#') {
            while (!eof() && peek() != '\n') {
                take();
            }
        }
        if (eof()) {
            return;
        }
        char c = peek();
        if (c == '\n') {
            take();
            return;
        }
        if (c == '\r') {
            take();
            if (peek() == '\n') {
                take();
            }
            return;
        }
        throw error("trailing-content", line,
                "语句结束后出现意外内容 '" + c + "'（本子集不支持一行多条语句）");
    }

    // -------------------------------------------------------------------- 键

    private List<String> parseDottedPath() {
        List<String> segments = new ArrayList<>();
        segments.add(parseKeySegment());
        while (true) {
            skipSpaceAndTab();
            if (peek() != '.') {
                break;
            }
            take();
            skipSpaceAndTab();
            segments.add(parseKeySegment());
        }
        return segments;
    }

    private String parseKeySegment() {
        if (eof()) {
            throw error("malformed-key", line, "期望一个键，输入已结束");
        }
        char c = peek();
        if (c == '"') {
            return parseBasicString(false);
        }
        if (c == '\'') {
            return parseLiteralString(false);
        }
        int start = pos;
        while (!eof()) {
            char ch = peek();
            boolean bare = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-';
            if (!bare) {
                break;
            }
            take();
        }
        if (pos == start) {
            throw error("malformed-key", line,
                    "无法识别的键起始字符 '" + c + "'（裸键只允许 A-Za-z0-9_-；其他字符必须用引号）");
        }
        return src.substring(start, pos);
    }

    // ------------------------------------------------------------------ 值

    private TomlValue parseValue() {
        if (eof()) {
            throw error("unterminated-value", line, "期望一个值，输入已结束");
        }
        char c = peek();
        return switch (c) {
            case '"' -> new TomlValue.Str(parseBasicString(startsWith("\"\"\"")));
            case '\'' -> new TomlValue.Str(parseLiteralString(startsWith("'''")));
            case 't' -> {
                expectWord("true");
                yield new TomlValue.Bool(true);
            }
            case 'f' -> {
                expectWord("false");
                yield new TomlValue.Bool(false);
            }
            case '[' -> parseArray();
            case '{' -> throw error("inline-table", line,
                    "内联表 '{ ... }' 不在支持子集内（mods.toml 家族不需要，改用 [table] / [[table]] 表头）");
            default -> parseBareTokenValue();
        };
    }

    private TomlValue parseArray() {
        int startLine = line;
        take();
        List<TomlValue> elements = new ArrayList<>();
        while (true) {
            skipTrivia();
            if (eof()) {
                throw error("unterminated-array", startLine, "数组未闭合（起始行 " + startLine + "）");
            }
            if (peek() == ']') {
                take();
                break;
            }
            elements.add(parseValue());
            skipTrivia();
            if (eof()) {
                throw error("unterminated-array", startLine, "数组未闭合（起始行 " + startLine + "）");
            }
            char c = peek();
            if (c == ',') {
                take();
                continue;
            }
            if (c == ']') {
                take();
                break;
            }
            throw error("malformed-array", line,
                    "数组元素后只能是 ',' 或 ']'，实际为 '" + c + "'（数组内不支持内联表/裸字面量）");
        }
        return new TomlValue.Arr(elements);
    }

    /** 处理整数、以及所有"看起来像值但子集不支持"的裸 token。 */
    private TomlValue parseBareTokenValue() {
        int tokenLine = line;
        int start = pos;
        while (!eof()) {
            char c = peek();
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == ',' || c == ']'
                    || c == '}' || c == '#' || c == '=') {
                break;
            }
            take();
        }
        String token = src.substring(start, pos);
        if (token.isEmpty()) {
            throw error("unterminated-value", tokenLine, "期望一个值，实际为 '" + peek() + "'");
        }
        if (FLOAT_SPECIAL.matcher(token).matches()) {
            throw error("float-literal", tokenLine,
                    "浮点字面量 '" + token + "' 不在支持子集内（本子集只接受整数；字符串请加引号）");
        }
        if (DATE_LIKE.matcher(token).matches() || token.indexOf(':') >= 0) {
            throw error("datetime-literal", tokenLine,
                    "日期时间字面量 '" + token + "' 不在支持子集内（请写成带引号的字符串）");
        }
        if (token.indexOf('.') >= 0 || containsExponent(token)) {
            throw error("float-literal", tokenLine,
                    "浮点字面量 '" + token + "' 不在支持子集内（本子集只接受整数；字符串请加引号）");
        }
        Long integer = parseInteger(token);
        if (integer != null) {
            return new TomlValue.Int(integer);
        }
        throw error("unsupported-value", tokenLine,
                "无法识别的值 '" + token + "'（本子集支持：字符串、整数、布尔、数组）");
    }

    private static boolean containsExponent(String token) {
        if (token.length() < 2) {
            return false;
        }
        boolean digit = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c >= '0' && c <= '9') {
                digit = true;
            } else if ((c == 'e' || c == 'E') && digit) {
                return true;
            }
        }
        return false;
    }

    /** 解析整数；不合法的整数返回 null（由调用方报 unsupported-value）。 */
    private static Long parseInteger(String token) {
        if (token.isEmpty()) {
            return null;
        }
        String body = token;
        boolean negative = false;
        char sign = body.charAt(0);
        if (sign == '+' || sign == '-') {
            negative = sign == '-';
            body = body.substring(1);
        }
        if (body.isEmpty()) {
            return null;
        }
        try {
            long value;
            if (body.startsWith("0x") || body.startsWith("0X")) {
                value = Long.parseLong(body.substring(2).replace("_", ""), 16);
            } else if (body.startsWith("0o") || body.startsWith("0O")) {
                value = Long.parseLong(body.substring(2).replace("_", ""), 8);
            } else if (body.startsWith("0b") || body.startsWith("0B")) {
                value = Long.parseLong(body.substring(2).replace("_", ""), 2);
            } else {
                if (!body.matches("0|[1-9][0-9_]*")) {
                    return null;
                }
                value = Long.parseLong(body.replace("_", ""), 10);
            }
            return negative ? -value : value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 字符串

    private String parseBasicString(boolean multi) {
        int startLine = line;
        take();
        if (multi) {
            take();
            take();
            if (peek() == '\r') {
                take();
            }
            if (peek() == '\n') {
                take();
            }
        }
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (eof()) {
                throw error("unterminated-string", startLine,
                        "基本字符串未闭合（起始行 " + startLine + "）");
            }
            if (multi && startsWith("\"\"\"")) {
                int quotes = countRun('"');
                if (quotes >= 6) {
                    throw error("unterminated-string", line,
                            "多行基本字符串末尾出现 6 个以上 '\"'，无法判定结束位置");
                }
                for (int i = 0; i < quotes - 3; i++) {
                    sb.append('"');
                }
                for (int i = 0; i < quotes; i++) {
                    take();
                }
                return sb.toString();
            }
            char c = peek();
            if (!multi && c == '"') {
                take();
                return sb.toString();
            }
            if (!multi && (c == '\n' || c == '\r')) {
                throw error("unterminated-string", startLine,
                        "单行基本字符串内出现换行（起始行 " + startLine + "）");
            }
            if (c != '\\') {
                sb.append(take());
                continue;
            }
            int escapeLine = line;
            take();
            if (eof()) {
                throw error("unterminated-string", startLine, "转义序列未结束");
            }
            char esc = peek();
            if (multi && (esc == '\n' || esc == '\r' || esc == ' ' || esc == '\t')) {
                throw error("line-ending-backslash", escapeLine,
                        "多行基本字符串的行尾反斜杠续行不在支持子集内");
            }
            take();
            switch (esc) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> sb.append((char) readHex(4, escapeLine));
                case 'U' -> sb.appendCodePoint((int) readHex(8, escapeLine));
                default -> throw error("unknown-escape", escapeLine,
                        "未知转义 '\\" + esc + "'（支持 \\\" \\\\ \\b \\f \\n \\r \\t \\uXXXX \\UXXXXXXXX）");
            }
        }
    }

    private String parseLiteralString(boolean multi) {
        int startLine = line;
        take();
        if (multi) {
            take();
            take();
            if (peek() == '\r') {
                take();
            }
            if (peek() == '\n') {
                take();
            }
        }
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (eof()) {
                throw error("unterminated-string", startLine,
                        "字面字符串未闭合（起始行 " + startLine + "）");
            }
            if (multi && startsWith("'''")) {
                int quotes = countRun('\'');
                if (quotes >= 6) {
                    throw error("unterminated-string", line,
                            "多行字面字符串末尾出现 6 个以上 '''，无法判定结束位置");
                }
                for (int i = 0; i < quotes - 3; i++) {
                    sb.append('\'');
                }
                for (int i = 0; i < quotes; i++) {
                    take();
                }
                return sb.toString();
            }
            char c = peek();
            if (!multi && c == '\'') {
                take();
                return sb.toString();
            }
            if (!multi && (c == '\n' || c == '\r')) {
                throw error("unterminated-string", startLine,
                        "单行字面字符串内出现换行（起始行 " + startLine + "）");
            }
            sb.append(take());
        }
    }

    private long readHex(int digits, int escapeLine) {
        if (pos + digits > src.length()) {
            throw error("unknown-escape", escapeLine, "\\u/\\U 转义位数不足");
        }
        String hex = src.substring(pos, pos + digits);
        if (!hex.matches("[0-9a-fA-F]{" + digits + "}")) {
            throw error("unknown-escape", escapeLine, "非法的十六进制转义 '" + hex + "'");
        }
        for (int i = 0; i < digits; i++) {
            take();
        }
        return Long.parseLong(hex, 16);
    }

    private int countRun(char c) {
        int n = 0;
        while (pos + n < src.length() && src.charAt(pos + n) == c) {
            n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ 表

    private TomlValue.Table resolveTable(List<String> segments, boolean arrayOfTables, int headerLine) {
        TomlValue.Table node = root;
        for (int i = 0; i < segments.size() - 1; i++) {
            String segment = segments.get(i);
            TomlValue existing = node.find(segment).orElse(null);
            if (existing == null) {
                TomlValue.Table child = TomlValue.Table.newTable();
                node.putTable(segment, child);
                node = child;
            } else if (existing instanceof TomlValue.Table table) {
                node = table;
            } else {
                throw error("table-path-conflict", headerLine,
                        "表路径段 '" + segment + "' 已被非表值占用，无法继续展开");
            }
        }
        String last = segments.get(segments.size() - 1);
        TomlValue existing = node.find(last).orElse(null);

        if (arrayOfTables) {
            if (existing == null) {
                TomlValue.Table element = TomlValue.Table.newTable();
                node.set(last, new TomlValue.Arr(List.of(element)));
                return element;
            }
            if (existing instanceof TomlValue.Arr arr) {
                for (TomlValue element : arr.elements()) {
                    if (!(element instanceof TomlValue.Table)) {
                        throw error("table-redefinition", headerLine,
                                "键 '" + last + "' 已存在同名数组但不是数组表，无法用 [[...]] 追加");
                    }
                }
                TomlValue.Table element = TomlValue.Table.newTable();
                List<TomlValue> elements = new ArrayList<>(arr.elements());
                elements.add(element);
                node.set(last, new TomlValue.Arr(elements));
                return element;
            }
            throw error("table-redefinition", headerLine,
                    "键 '" + last + "' 已作为普通表或值存在，不能再用 [[...]] 追加");
        }

        if (existing == null) {
            TomlValue.Table table = TomlValue.Table.newTable();
            table.markExplicit();
            node.set(last, table);
            return table;
        }
        if (existing instanceof TomlValue.Table table) {
            if (table.isExplicit()) {
                throw error("table-redefinition", headerLine, "表 '" + last + "' 被重复定义");
            }
            table.markExplicit();
            return table;
        }
        throw error("table-redefinition", headerLine,
                "键 '" + last + "' 已被值占用，不能用作 [table] 表名");
    }

    // ------------------------------------------------------------------ 词法

    private void expectWord(String word) {
        if (!startsWith(word)) {
            throw error("unsupported-value", line,
                    "无法识别的值（期望 '" + word + "'，实际为 '" + peek() + "'）");
        }
        for (int i = 0; i < word.length(); i++) {
            take();
        }
        if (!eof()) {
            char next = peek();
            boolean bare = (next >= 'A' && next <= 'Z') || (next >= 'a' && next <= 'z')
                    || (next >= '0' && next <= '9') || next == '_' || next == '-';
            if (bare) {
                throw error("unsupported-value", line, "布尔字面量后有非法字符 '" + next + "'");
            }
        }
    }

    private void expect(char expected, String construct, String detail) {
        if (peek() != expected) {
            throw error(construct, line, detail + "（实际为 '" + peek() + "'）");
        }
        take();
    }

    private void skipSpaceAndTab() {
        while (!eof() && (peek() == ' ' || peek() == '\t')) {
            take();
        }
    }

    /** 跳过空白、换行与注释；数组内部与语句之间使用。 */
    private void skipTrivia() {
        while (!eof()) {
            char c = peek();
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                take();
                continue;
            }
            if (c == '#') {
                while (!eof() && peek() != '\n') {
                    take();
                }
                continue;
            }
            break;
        }
    }

    private boolean eof() {
        return pos >= src.length();
    }

    private char peek() {
        return pos < src.length() ? src.charAt(pos) : '\0';
    }

    private char take() {
        char c = src.charAt(pos++);
        if (c == '\n') {
            line++;
        }
        return c;
    }

    private boolean startsWith(String token) {
        return src.startsWith(token, pos);
    }

    private TomlParseException error(String construct, int atLine, String detail) {
        return new TomlParseException(path, atLine, construct, detail);
    }
}
