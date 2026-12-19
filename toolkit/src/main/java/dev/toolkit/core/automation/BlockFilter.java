package dev.toolkit.core.automation;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * What {@code mine} should look for. The user-facing parameter is a block id
 * (exact or a substring such as {@code _ore}), which keeps the task honest about
 * what it is targeting instead of mining "anything valuable".
 */
public interface BlockFilter {

    boolean matches(String blockId);

    String describe();

    static BlockFilter exact(String id) {
        String target = normalize(id);
        return new BlockFilter() {
            @Override
            public boolean matches(String blockId) {
                return target.equals(normalize(blockId));
            }

            @Override
            public String describe() {
                return "id=" + target;
            }
        };
    }

    static BlockFilter contains(String token) {
        String needle = token == null ? "" : token.trim().toLowerCase(java.util.Locale.ROOT);
        if (needle.isEmpty()) {
            throw new IllegalArgumentException("a block filter needs a non-empty token");
        }
        return new BlockFilter() {
            @Override
            public boolean matches(String blockId) {
                return blockId != null && blockId.toLowerCase(java.util.Locale.ROOT).contains(needle);
            }

            @Override
            public String describe() {
                return "id~" + needle;
            }
        };
    }

    static BlockFilter anyOf(String... ids) {
        List<String> targets = Arrays.stream(ids).map(BlockFilter::normalize).toList();
        return new BlockFilter() {
            @Override
            public boolean matches(String blockId) {
                return targets.contains(normalize(blockId));
            }

            @Override
            public String describe() {
                return "anyOf=" + targets;
            }
        };
    }

    /** Adds the default namespace so {@code stone} and {@code minecraft:stone} are the same block. */
    static String normalize(String id) {
        if (id == null) {
            return "";
        }
        String trimmed = id.trim().toLowerCase(java.util.Locale.ROOT);
        return trimmed.indexOf(':') >= 0 ? trimmed : "minecraft:" + trimmed;
    }

    /** Used only by tests/UI to display a filter without a game. */
    static String describeOr(String text, Function<String, String> fallback) {
        return text == null || text.isBlank() ? fallback.apply("") : text;
    }
}
