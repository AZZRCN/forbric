package dev.forbric.startupagent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Configuration for the screen-input driver.
 *
 * <p>Two independent files, because the two capabilities have different shapes:
 *
 * <ul>
 *   <li><b>Auto-dismiss</b> ({@code forbric.screenInput.autoDismiss}) is a list of RULES. A rule
 *       is only consulted when the screen is already up; it names text that must be visible on
 *       that screen and the exact button label it may press. A rule cannot click a screen it does
 *       not recognise, and no rule can ever press a destructive label (that check is in
 *       {@link ScreenInput}, not in the data).</li>
 *   <li><b>Script</b> ({@code forbric.screenInput.script}) is an ordered list of wait/click/key
 *       actions, each executed only when a screen is actually displayed. It exists so a one-off
 *       flow (a menu with no stable label, say) can be driven without adding another auto rule.</li>
 * </ul>
 *
 * <p>Both files are JSON and are parsed with {@link Json}. Unknown keys are rejected: a typo in a
 * rule must fail loudly instead of silently doing nothing while the run continues.
 */
final class ScreenInputConfig {
    /** A single allowlisted dismissal of a screen. */
    static final class Rule {
        final String id;
        /** At least one of these case-insensitive substrings must appear in the screen text. */
        final List<String> requireAnyText;
        /** Every one of these case-insensitive substrings must appear in the screen text. */
        final List<String> requireAllText;
        /** Exact, case-insensitive button labels this rule may press. */
        final List<String> buttons;

        Rule(String id, List<String> requireAnyText, List<String> requireAllText, List<String> buttons) {
            this.id = id;
            this.requireAnyText = requireAnyText;
            this.requireAllText = requireAllText;
            this.buttons = buttons;
        }

        boolean matchesText(List<String> screenText) {
            String joined = String.join("\n", screenText).toLowerCase(Locale.ROOT);
            for (String required : requireAllText) {
                if (!joined.contains(required.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
            if (!requireAnyText.isEmpty()) {
                for (String candidate : requireAnyText) {
                    if (joined.contains(candidate.toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        }
    }

    /** A per-run input script action. Exactly one of the three kinds is set. */
    static final class ScriptAction {
        /** Delay before this action runs, in milliseconds. */
        final long waitBeforeMs;
        /** Click coordinates (screen pixels), or null. */
        final Double x;
        final Double y;
        /** Key name (e.g. {@code enter}, {@code escape}, {@code a}), or null. */
        final String key;

        ScriptAction(long waitBeforeMs, Double x, Double y, String key) {
            this.waitBeforeMs = waitBeforeMs;
            this.x = x;
            this.y = y;
            this.key = key;
        }

        boolean isClick() {
            return x != null && y != null;
        }

        boolean isKey() {
            return key != null;
        }
    }

    int pollMillis = 500;
    int settleMillis = 800;
    int maxDismissals = 12;
    final List<Rule> rules = new ArrayList<>();

    static ScreenInputConfig loadAutoDismiss(Path file) throws IOException {
        ScreenInputConfig config = new ScreenInputConfig();
        Map<String, Object> root = Json.asObject(Json.parse(read(file)));
        for (String key : root.keySet()) {
            switch (key) {
                case "schema" -> {
                    int schema = Json.asInt(root.get(key), 1);
                    if (schema != 1) {
                        throw new IllegalArgumentException("unsupported auto-dismiss config schema " + schema);
                    }
                }
                case "pollMillis" -> config.pollMillis = positive(Json.asInt(root.get(key), config.pollMillis), "pollMillis");
                case "settleMillis" -> config.settleMillis = positive(Json.asInt(root.get(key), config.settleMillis), "settleMillis");
                case "maxDismissals" -> config.maxDismissals = positive(Json.asInt(root.get(key), config.maxDismissals), "maxDismissals");
                case "rules" -> {
                    for (Object element : Json.asArray(root.get(key))) {
                        config.rules.add(parseRule(Json.asObject(element)));
                    }
                }
                default -> throw new IllegalArgumentException("unknown auto-dismiss key '" + key + "'");
            }
        }
        if (config.rules.isEmpty()) {
            throw new IllegalArgumentException("auto-dismiss config has no rules; refusing to run an empty allowlist");
        }
        return config;
    }

    private static Rule parseRule(Map<String, Object> map) {
        String id = null;
        List<String> requireAny = List.of();
        List<String> requireAll = List.of();
        List<String> buttons = List.of();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            switch (entry.getKey()) {
                case "id" -> id = Json.asString(entry.getValue());
                case "requireAnyText" -> requireAny = Json.asStringList(entry.getValue());
                case "requireAllText" -> requireAll = Json.asStringList(entry.getValue());
                case "buttons" -> buttons = Json.asStringList(entry.getValue());
                default -> throw new IllegalArgumentException("unknown rule key '" + entry.getKey() + "'");
            }
        }
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("every auto-dismiss rule needs a non-empty 'id'");
        }
        if (buttons.isEmpty()) {
            throw new IllegalArgumentException("auto-dismiss rule '" + id + "' has no buttons");
        }
        if (requireAny.isEmpty() && requireAll.isEmpty()) {
            throw new IllegalArgumentException("auto-dismiss rule '" + id + "' matches every screen; name the screen text it must see");
        }
        return new Rule(id, requireAny, requireAll, buttons);
    }

    static List<ScriptAction> loadScript(Path file) throws IOException {
        Map<String, Object> root = Json.asObject(Json.parse(read(file)));
        List<ScriptAction> actions = new ArrayList<>();
        for (Map.Entry<String, Object> entry : root.entrySet()) {
            if (!entry.getKey().equals("schema") && !entry.getKey().equals("actions")) {
                throw new IllegalArgumentException("unknown input-script key '" + entry.getKey() + "'");
            }
        }
        if (root.containsKey("schema") && Json.asInt(root.get("schema"), 1) != 1) {
            throw new IllegalArgumentException("unsupported input-script schema");
        }
        Object rawActions = root.get("actions");
        if (rawActions == null) {
            throw new IllegalArgumentException("input script has no 'actions' array");
        }
        for (Object element : Json.asArray(rawActions)) {
            Map<String, Object> action = Json.asObject(element);
            long waitBefore = 0;
            Double x = null;
            Double y = null;
            String key = null;
            for (Map.Entry<String, Object> entry : action.entrySet()) {
                switch (entry.getKey()) {
                    case "waitMs" -> waitBefore = Math.max(0, Json.asInt(entry.getValue(), 0));
                    case "click" -> {
                        List<Object> xy = Json.asArray(entry.getValue());
                        if (xy.size() != 2) {
                            throw new IllegalArgumentException("'click' needs [x, y]");
                        }
                        x = number(xy.get(0));
                        y = number(xy.get(1));
                    }
                    case "key" -> key = Json.asString(entry.getValue());
                    default -> throw new IllegalArgumentException("unknown input action key '" + entry.getKey() + "'");
                }
            }
            boolean hasClick = x != null && y != null;
            boolean hasKey = key != null;
            boolean hasWait = waitBefore > 0;
            if ((hasClick ? 1 : 0) + (hasKey ? 1 : 0) + (hasWait ? 1 : 0) != 1) {
                throw new IllegalArgumentException("each input action must be exactly one of waitMs, click, key");
            }
            actions.add(new ScriptAction(waitBefore, x, y, key));
        }
        if (actions.isEmpty()) {
            throw new IllegalArgumentException("input script has no actions");
        }
        return actions;
    }

    private static double number(Object value) {
        if (value instanceof Double d) {
            return d;
        }
        throw new IllegalArgumentException("expected a number, got " + value);
    }

    private static int positive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }
}
