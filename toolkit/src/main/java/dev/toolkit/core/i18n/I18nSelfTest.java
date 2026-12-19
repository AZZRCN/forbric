package dev.toolkit.core.i18n;

import dev.toolkit.core.automation.PathStatus;
import dev.toolkit.core.automation.TaskStatus;
import dev.toolkit.core.predict.PredictionStatus;
import dev.toolkit.core.rules.Badge;
import dev.toolkit.core.rules.DataScope;
import dev.toolkit.core.rules.Reach;
import dev.toolkit.core.rules.Rule;
import dev.toolkit.core.rules.RuleCatalog;
import dev.toolkit.core.surgery.SurgeryMode;
import dev.toolkit.core.surgery.SurgeryRefusal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline gate for the localisation round. No Minecraft class is loaded: the
 * language files are plain JSON and the screen sources are read as text.
 *
 * <p>It enforces:
 * <ol>
 *   <li><b>key-set equality</b> between {@code en_us.json} (source of truth) and
 *       {@code zh_cn.json}, so a future string cannot ship untranslated;</li>
 *   <li><b>placeholder equality</b> per key ({@code %s}/{@code %d} counts and
 *       order), so a translated sentence cannot lose an argument;</li>
 *   <li><b>every dynamic key family exists</b>: badges, data scopes, reaches,
 *       prediction/task/path statuses, the 13 rule id keys;</li>
 *   <li><b>no user-visible literal left in UI classes</b>: the screen/tab/HUD
 *       files are scanned for string literals on text-rendering or widget lines.
 *       Only a documented allowlist of technical identifiers may remain.</li>
 * </ol>
 */
public final class I18nSelfTest {

    private static final List<String> UI_FILES = List.of(
            "main/java/dev/toolkit/client/ToolkitScreen.java",
            "main/java/dev/toolkit/client/PredictionScreen.java",
            "main/java/dev/toolkit/client/SnapshotTab.java",
            "main/java/dev/toolkit/client/automation/AutomationTab.java",
            "main/java/dev/toolkit/client/automation/AutomationConsentScreen.java",
            "main/java/dev/toolkit/client/automation/AutomationScreen.java",
            "main/java/dev/toolkit/client/automation/AutomationClient.java",
            "main/java/dev/toolkit/client/rules/RulesScreen.java",
            "main/java/dev/toolkit/client/rules/RulesClient.java",
            "main/java/dev/toolkit/client/RowListWidget.java",
            "main/java/dev/toolkit/client/reload/ReloadTab.java",
            "main/java/dev/toolkit/client/overlay/WorldgenOverlayScreen.java",
            "main/java/dev/toolkit/client/overlay/WorldgenOverlay.java",
            "main/java/dev/toolkit/client/item/ItemTab.java",
            "main/java/dev/toolkit/client/item/ItemWorkshopScreen.java",
            "main/java/dev/toolkit/client/item/TradesTab.java",
            "main/java/dev/toolkit/client/surgery/SurgeryTab.java");

    /**
     * Literals that are identifiers or values, never prose. Each entry states why
     * it is allowed; the test fails on anything not listed here.
     */
    private static final Set<String> ALLOWED_LITERALS = Set.of(
            // Java null rendering in the value editor.
            "null",
            // Default field name in the search box.
            "destroySpeed",
            // Default block id in the mine task's parameter box.
            "minecraft:diamond_ore",
            // Default invalidation-hook list in the patches tab.
            "resetSpecialPrices,updateSpecialPrices",
            // Trigger id passed to the globals reload (log label, not prose).
            "ui");

    /** Strings that are only formats or separators, never translatable prose. */
    private static final Set<String> FORMAT_ONLY = Set.of(
            "", " ", "  ", "   ", "    ", "\n", "\t", " - ", "  |  ", "  -  ", "/",
            "...", "%.1f", "%.2f", "%.1f/%.2f", "[,;\\s]+", "~", "=");

    private static int failures;

    private I18nSelfTest() {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of(System.getProperty("toolkit.source.dir", "src"));
        Map<String, String> en = readLang(root.resolve(
                "main/resources/assets/toolkit/lang/en_us.json"));
        Map<String, String> zh = readLang(root.resolve(
                "main/resources/assets/toolkit/lang/zh_cn.json"));

        testKeySets(en, zh);
        testPlaceholders(en, zh);
        testDynamicFamilies(en);
        testI18nLiteralsExist(root, en);
        testNoLiteralLeftInUi(root);

        System.out.println("[I18nSelfTest] " + (failures == 0 ? "PASS" : "FAIL")
                + " strings=" + en.size() + " failures=" + failures);
        if (failures != 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------- key parity

    private static void testKeySets(Map<String, String> en, Map<String, String> zh) {
        check("en_us is not empty", en.size() > 100);
        Set<String> missingZh = new LinkedHashSet<>(en.keySet());
        missingZh.removeAll(zh.keySet());
        Set<String> extraZh = new LinkedHashSet<>(zh.keySet());
        extraZh.removeAll(en.keySet());
        check("zh_cn has every en_us key (missing: " + missingZh + ")", missingZh.isEmpty());
        check("zh_cn has no key absent from en_us (extra: " + extraZh + ")", extraZh.isEmpty());
    }

    private static void testPlaceholders(Map<String, String> en, Map<String, String> zh) {
        for (Map.Entry<String, String> entry : en.entrySet()) {
            List<String> a = placeholders(entry.getValue());
            List<String> b = placeholders(zh.get(entry.getKey()));
            check("placeholder(s) match for " + entry.getKey() + " en=" + a + " zh=" + b,
                    a.equals(b));
        }
    }

    private static List<String> placeholders(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        Matcher matcher = Pattern.compile("%(?:\\d+\\$)?[sd]").matcher(text);
        while (matcher.find()) {
            out.add(matcher.group());
        }
        return out;
    }

    // ------------------------------------------------------ dynamic key checks

    private static void testDynamicFamilies(Map<String, String> en) {
        for (Badge badge : Badge.values()) {
            require(en, badge.key(), "badge " + badge.name());
            require(en, badge.key() + ".tooltip", "badge tooltip " + badge.name());
        }
        for (DataScope scope : DataScope.values()) {
            require(en, scope.key(), "data scope " + scope.name());
            require(en, scope.whyKey(), "data scope why " + scope.name());
        }
        for (Reach reach : Reach.values()) {
            require(en, reach.key(), "reach " + reach.name());
        }
        for (PredictionStatus status : PredictionStatus.values()) {
            require(en, status.key(), "prediction status " + status.name());
        }
        for (TaskStatus status : TaskStatus.values()) {
            require(en, status.key(), "task status " + status.name());
        }
        for (PathStatus status : PathStatus.values()) {
            require(en, status.key(), "path status " + status.name());
        }
        for (Rule rule : RuleCatalog.defaults()) {
            require(en, "toolkit.rule." + rule.id() + ".title", "rule title " + rule.id());
            require(en, "toolkit.rule." + rule.id() + ".desc", "rule description " + rule.id());
            require(en, "toolkit.rule." + rule.id() + ".remote", "rule remote note " + rule.id());
        }
        for (String impact : IMPACT_KEYS) {
            require(en, impact, "impact line");
        }
        for (String key : ITEM_PROBLEM_KEYS) {
            require(en, "toolkit.item.problem." + key, "item problem " + key);
        }
        for (String key : TRADE_PROBLEM_KEYS) {
            require(en, "toolkit.trade.problem." + key, "trade problem " + key);
        }
        for (String key : ITEM_FAMILY_KEYS) {
            require(en, key, "item family");
        }
        for (String key : RELOAD_FAMILY_KEYS) {
            require(en, key, "reload family");
        }
        for (String key : OVERLAY_FAMILY_KEYS) {
            require(en, key, "overlay family");
        }
        // Method surgery: every mode and every named refusal must have its own
        // sentence, because the UI builds those keys from the enum ids.
        for (SurgeryMode mode : SurgeryMode.values()) {
            require(en, "toolkit.surgery.mode." + mode.id(), "surgery mode " + mode.name());
        }
        for (SurgeryRefusal refusal : SurgeryRefusal.values()) {
            require(en, refusal.key(), "surgery refusal " + refusal.name());
        }
    }

    /** Every problem code the item model/client can emit has its own explanation. */
    private static final List<String> ITEM_PROBLEM_KEYS = List.of(
            "item.missing", "item.whitespace", "item.invalid", "item.unknown",
            "count.range", "count.max", "name.length", "name.newline",
            "lore.count", "lore.length", "lore.newline",
            "enchant.count", "enchant.id", "enchant.level", "enchant.invalid",
            "enchant.unknown", "attribute.count", "attribute.id", "attribute.amount",
            "attribute.operation", "attribute.slot", "attribute.invalid",
            "attribute.unknown", "damage.range", "damage.not.damageable", "damage.max",
            "nbt.parse", "target.missing", "target.failed", "readonly", "no.level",
            "no.player", "no.server.player", "slot.kind", "slot.hotbar", "slot.menu",
            "slot.menu.missing", "slot.menu.missing.server", "preset.name",
            "preset.missing", "preset.malformed", "preset.kind", "preset.version",
            "preset.read", "preset.write", "preset.delete", "duplicate.empty",
            "inventory.full");

    private static final List<String> TRADE_PROBLEM_KEYS = List.of(
            "index", "index.range", "cost.a.item", "cost.a.count", "cost.b.item",
            "cost.b.count", "result.item", "result.count", "result.count.max",
            "max.uses", "uses", "xp",
            "price.multiplier", "special.price", "no.villager", "no.offers",
            "bulk.unchanged", "item.invalid", "item.unknown", "target.missing",
            "target.failed");

    /**
     * Dynamic families the screens build with a suffix. The literal scan cannot
     * see these, so they are listed here (the same reason the rule/status
     * families above are listed).
     */
    private static final List<String> ITEM_FAMILY_KEYS = List.of(
            "toolkit.item.tab.fields", "toolkit.item.tab.nbt", "toolkit.item.tab.presets",
            "toolkit.item.op.give", "toolkit.item.op.duplicate", "toolkit.item.op.delete",
            "toolkit.item.route.fields", "toolkit.item.route.nbt",
            "toolkit.item.source.server", "toolkit.item.source.client",
            "toolkit.item.source.none", "toolkit.item.source.nosave",
            "toolkit.item.unbreakable.on", "toolkit.item.unbreakable.off",
            "toolkit.item.status.saved", "toolkit.item.status.noServer");

    private static final List<String> RELOAD_FAMILY_KEYS = List.of(
            "toolkit.reload.status.none", "toolkit.reload.status.targeting",
            "toolkit.reload.status.unknown", "toolkit.reload.line.fullService",
            "toolkit.reload.line.targetService", "toolkit.reload.line.fallbackService",
            "toolkit.reload.line.target", "toolkit.reload.line.map",
            "toolkit.reload.line.full");

    private static final List<String> OVERLAY_FAMILY_KEYS = List.of(
            "toolkit.overlay.toggle.ores", "toolkit.overlay.toggle.structures",
            "toolkit.overlay.toggle.slime", "toolkit.overlay.toggle.borders",
            "toolkit.overlay.on", "toolkit.overlay.off",
            "toolkit.overlay.query.box", "toolkit.overlay.query.button",
            "toolkit.overlay.hud.local", "toolkit.overlay.hud.ores",
            "toolkit.overlay.hud.structures", "toolkit.overlay.hud.slime");

    private static final List<String> IMPACT_KEYS = List.of(
            "toolkit.impact.readers.unknown",
            "toolkit.impact.readers.zero",
            "toolkit.impact.readers",
            "toolkit.impact.readers.incomplete",
            "toolkit.impact.static",
            "toolkit.impact.final",
            "toolkit.impact.hooks",
            "toolkit.impact.no.hooks",
            "toolkit.impact.identity",
            "toolkit.impact.saved.none",
            "toolkit.impact.saved.write",
            "toolkit.impact.saved.unknown",
            "toolkit.impact.last.saved",
            "toolkit.impact.last.runtime",
            "toolkit.impact.patch",
            "toolkit.impact.patch.none",
            "toolkit.impact.all.known");

    private static void require(Map<String, String> en, String key, String what) {
        check(what + " key exists: " + key, en.containsKey(key));
    }

    // ------------------------------------------------- I18n literals exist

    private static void testI18nLiteralsExist(Path root, Map<String, String> en) throws IOException {
        List<Path> sources = new ArrayList<>();
        try (var stream = Files.walk(root.resolve("main/java"))) {
            stream.filter(path -> path.toString().endsWith(".java")).forEach(sources::add);
        }
        Pattern literal = Pattern.compile("\"(toolkit\\.[a-zA-Z0-9_.-]+)\"");
        int checked = 0;
        for (Path source : sources) {
            for (String line : Files.readAllLines(source, StandardCharsets.UTF_8)) {
                if (!line.contains("I18n.") && !source.getFileName().toString()
                        .equals("ImpactModel.java")) {
                    continue;
                }
                Matcher matcher = literal.matcher(line);
                while (matcher.find()) {
                    String key = matcher.group(1);
                    if (key.endsWith(".")) {
                        continue;
                    }
                    checked++;
                    check("I18n literal key defined: " + key, en.containsKey(key));
                }
            }
        }
        check("found I18n literal keys in the sources", checked > 300);

        // Every snapshot refusal code gets its own explanation key.
        for (String key : en.keySet()) {
            if (!key.startsWith("toolkit.snapshot.refusal.")) {
                continue;
            }
            String code = key.substring("toolkit.snapshot.refusal.".length());
            if (code.equals("line") || code.equals("other")) {
                continue;
            }
            boolean referenced = false;
            for (Path source : sources) {
                String text = Files.readString(source, StandardCharsets.UTF_8);
                if (text.contains("\"" + code + "\"")) {
                    referenced = true;
                    break;
                }
            }
            check("snapshot refusal code is produced by the code: " + code, referenced);
        }
    }

    // ------------------------------------------------ no leftover UI literals

    private static void testNoLiteralLeftInUi(Path root) throws IOException {
        Pattern literal = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");
        int scanned = 0;
        for (String relative : UI_FILES) {
            Path file = root.resolve(relative);
            check("UI file exists: " + relative, Files.exists(file));
            if (!Files.exists(file)) {
                continue;
            }
            String text = stripComments(Files.readString(file, StandardCharsets.UTF_8));
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (!isUiLine(line)) {
                    continue;
                }
                // A call may wrap: keep reading while its parentheses are open.
                StringBuilder window = new StringBuilder(line);
                int depth = parenDepth(line);
                for (int j = 1; j <= 3 && depth > 0 && i + j < lines.length; j++) {
                    String next = lines[i + j];
                    depth += parenDepth(next);
                    if (next.contains("System.out") || next.contains("System.err")) {
                        // Log-only text is explicitly out of scope.
                        continue;
                    }
                    window.append('\n').append(next);
                }
                Matcher matcher = literal.matcher(window);
                while (matcher.find()) {
                    String value = unescape(matcher.group(1));
                    if (allowedUiLiteral(value)) {
                        continue;
                    }
                    scanned++;
                    fail(relative + ":" + (i + 1) + " untranslated UI literal: \"" + value + "\"");
                }
            }
        }
        check("scanned UI files for literals", scanned == 0);
    }

    private static boolean isUiLine(String line) {
        if (line.contains("System.out") || line.contains("System.err")) {
            return false;
        }
        return line.contains("graphics.text(")
                || line.contains("Button.builder(")
                || line.contains("Component.literal(")
                || line.contains("new EditBox(")
                || line.contains(".setMessage(");
    }

    private static int parenDepth(String line) {
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
        }
        return depth;
    }

    private static boolean allowedUiLiteral(String value) {
        if (value.isEmpty() || value.isBlank()) {
            return true;
        }
        // Translation keys are not prose.
        if (value.startsWith("toolkit.") || value.startsWith("key.")) {
            return true;
        }
        // Formats, separators and regular expressions.
        if (FORMAT_ONLY.contains(value)) {
            return true;
        }
        if (!value.chars().anyMatch(Character::isLetter)) {
            return true;
        }
        return ALLOWED_LITERALS.contains(value);
    }

    /** Removes line and block comments so a comment cannot fail the literal scan. */
    private static String stripComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        boolean lineComment = false;
        boolean blockComment = false;
        boolean inString = false;
        boolean escape = false;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';
            if (lineComment) {
                if (c == '\n') {
                    lineComment = false;
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (blockComment) {
                if (c == '*' && next == '/') {
                    blockComment = false;
                    out.append("  ");
                    i++;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (inString) {
                out.append(c);
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                lineComment = true;
                out.append("  ");
                i++;
            } else if (c == '/' && next == '*') {
                blockComment = true;
                out.append("  ");
                i++;
            } else if (c == '"') {
                inString = true;
                out.append(c);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String unescape(String value) {
        return value.replace("\\\"", "\"").replace("\\\\", "\\")
                .replace("\\n", "\n").replace("\\t", "\t");
    }

    // --------------------------------------------------------------- language

    /**
     * Minimal reader for a flat JSON object of string values. It intentionally
     * accepts only this shape, which is all a language file is: no dependency on
     * Gson (the offline test must run without a game classpath).
     */
    private static Map<String, String> readLang(Path path) throws IOException {
        check("language file exists: " + path, Files.exists(path));
        Map<String, String> out = new LinkedHashMap<>();
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        Pattern entry = Pattern.compile("^\\s*\"([^\"]+)\"\\s*:\\s*\"(.*)\"\\s*,?\\s*$");
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.trim().equals("{") || line.trim().equals("}")) {
                continue;
            }
            Matcher matcher = entry.matcher(line);
            if (!matcher.matches()) {
                fail(path.getFileName() + ":" + (i + 1) + " is not a flat string entry: " + line);
                continue;
            }
            String value = matcher.group(2).replace("\\\"", "\"").replace("\\\\", "\\");
            out.put(matcher.group(1), value);
        }
        return out;
    }

    // ---------------------------------------------------------------- harness

    private static void check(String name, boolean ok) {
        if (!ok) {
            fail(name);
        }
    }

    private static void fail(String message) {
        failures++;
        System.out.println("[I18nSelfTest] FAIL " + message);
    }
}
