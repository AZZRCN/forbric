package dev.toolkit.core.reload;

import java.util.Locale;

/**
 * Resource-path normalisation for the targeted-reload dependency map.
 *
 * <p>The map speaks one language: a resource id in the game's own
 * {@code namespace:path} form (for example {@code minecraft:lang/en_us.json}).
 * A user or a proof driver may type it with an {@code assets/} prefix, without a
 * namespace, or with Windows-style separators, so the conversion is here and is
 * covered by the offline self-test rather than being re-implemented per caller.
 */
public final class ResourcePaths {

    private ResourcePaths() {}

    /**
     * Normalises a path the way the resource manager names it, or returns
     * {@code null} when the text cannot name a resource at all.
     *
     * <ul>
     *   <li>{@code assets/minecraft/lang/en_us.json} -&gt; {@code minecraft:lang/en_us.json}</li>
     *   <li>{@code lang/en_us.json} -&gt; {@code minecraft:lang/en_us.json}</li>
     *   <li>{@code minecraft:textures/block/stone.png} -&gt; unchanged</li>
     * </ul>
     */
    public static String normalise(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim().replace('\\', '/');
        if (text.isEmpty()) {
            return null;
        }
        if (text.regionMatches(true, 0, "assets/", 0, 7)) {
            // assets/<namespace>/<path>: the namespace is a path segment here, not
            // a prefix before a colon.
            String rest = text.substring(7);
            int slash = rest.indexOf('/');
            if (slash <= 0 || slash >= rest.length() - 1) {
                return null;
            }
            text = rest.substring(0, slash) + ":" + rest.substring(slash + 1);
        } else if (text.regionMatches(true, 0, "data/", 0, 5)) {
            // A data pack path is not a client resource; keep it as written so the
            // map can refuse it explicitly instead of matching by accident.
            text = text.substring(5);
        }
        int colon = text.indexOf(':');
        String namespace;
        String path;
        if (colon > 0 && colon < text.length() - 1) {
            namespace = text.substring(0, colon);
            path = text.substring(colon + 1);
        } else if (colon == 0) {
            namespace = "minecraft";
            path = text.substring(1);
        } else {
            namespace = "minecraft";
            path = text;
        }
        namespace = namespace.toLowerCase(Locale.ROOT);
        if (!isValidNamespace(namespace) || !isValidPath(path)) {
            return null;
        }
        return namespace + ":" + path;
    }

    /** The part after the colon, for namespace-agnostic directory matching. */
    public static String pathOf(String resourceId) {
        int colon = resourceId.indexOf(':');
        return colon >= 0 ? resourceId.substring(colon + 1) : resourceId;
    }

    /** The namespace, or {@code ""} when there is none. */
    public static String namespaceOf(String resourceId) {
        int colon = resourceId.indexOf(':');
        return colon > 0 ? resourceId.substring(0, colon) : "";
    }

    /**
     * Directory-prefix match. {@code directory} is recorded exactly as the
     * listener passed it to {@code listResources}, and the game's own contract is
     * that the directory has no trailing slash, so {@code lang} matches
     * {@code lang/en_us.json} and never {@code langfoo/x.json}.
     */
    public static boolean underDirectory(String resourceId, String directory) {
        if (directory == null || directory.isEmpty()) {
            return false;
        }
        String path = pathOf(resourceId);
        return path.startsWith(directory + "/");
    }

    private static boolean isValidNamespace(String namespace) {
        if (namespace.isEmpty()) {
            return false;
        }
        for (int i = 0; i < namespace.length(); i++) {
            char c = namespace.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidPath(String path) {
        if (path.isEmpty()) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '-' || c == '/';
            if (!ok) {
                return false;
            }
        }
        return !path.startsWith("/") && !path.endsWith("/") && !path.contains("//");
    }
}
