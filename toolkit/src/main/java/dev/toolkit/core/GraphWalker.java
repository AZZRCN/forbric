package dev.toolkit.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds a lazy tree over any live object.
 *
 * <p>The defaults are deliberately small enough that opening the editor on a
 * {@code ServerLevel} cannot hang the client: depth 7, 250 children per node,
 * 40 000 nodes per walk, values truncated at 160 characters. All of them are
 * configurable through system properties so a power user can raise them without
 * a rebuild.
 */
public final class GraphWalker {

    private static final String[] OPAQUE_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.", "it.unimi.", "org.lwjgl.",
            "org.slf4j.", "org.apache.logging.", "com.google.gson.", "com.mojang.blaze3d."
    };

    private final int maxDepth;
    private final int maxChildren;
    private final int maxNodes;
    private final int maxString;
    private final boolean includeStatic;
    private final AtomicInteger nodes = new AtomicInteger();

    public GraphWalker() {
        this(
                Integer.getInteger("toolkit.graph.maxDepth", 7),
                Integer.getInteger("toolkit.graph.maxChildren", 250),
                Integer.getInteger("toolkit.graph.maxNodes", 40_000),
                Integer.getInteger("toolkit.graph.maxString", 160),
                Boolean.getBoolean("toolkit.graph.static"));
    }

    public GraphWalker(int maxDepth, int maxChildren, int maxNodes, int maxString, boolean includeStatic) {
        this.maxDepth = Math.max(1, maxDepth);
        this.maxChildren = Math.max(1, maxChildren);
        this.maxNodes = Math.max(1, maxNodes);
        this.maxString = Math.max(8, maxString);
        this.includeStatic = includeStatic;
    }

    public static boolean isOpaque(Class<?> type) {
        String name = type.getName();
        for (String prefix : OPAQUE_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return type.isPrimitive();
    }

    public int maxDepth() {
        return this.maxDepth;
    }

    public int maxChildren() {
        return this.maxChildren;
    }

    public int maxString() {
        return this.maxString;
    }

    public boolean includeStatic() {
        return this.includeStatic;
    }

    public int nodeCount() {
        return this.nodes.get();
    }

    boolean reserveNode() {
        return this.nodes.incrementAndGet() <= this.maxNodes;
    }

    public GraphNode root(Object value) {
        return new GraphNode(this, null, null, value, value == null ? Object.class : value.getClass(), null, null, 0, null);
    }
}
