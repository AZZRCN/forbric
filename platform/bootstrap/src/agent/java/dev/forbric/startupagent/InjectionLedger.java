package dev.forbric.startupagent;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Records how many callbacks Mixin actually injected, per injector, from inside the running
 * launch.
 *
 * <p>This exists because every statement this project made about mixin hooks before it was a
 * statement about bytecode: a handler was "repaired", "live", "provably dead" or "disabled"
 * because the static passes said so. Two evidence documents say explicitly that this is not
 * proof ({@code GROUP-AWARE-DISABLE-2026-11-22.md}, {@code ANCHOR-RETARGET-DERIVED-2026-11-22.md}).
 * Mixin already holds the number that settles it - {@code InjectionInfo.getInjectedCallbackCount()},
 * incremented once per callback it writes into a target method - so the instrument reads Mixin's
 * own count instead of re-deriving one.
 *
 * <p>Two facts are recorded, deliberately separate:
 * <ul>
 *   <li><b>injected</b>: callbacks written into the target class at apply time. Zero means the
 *       injection point never matched, full stop. It is not a statement about whether the target
 *       method later ran.</li>
 *   <li><b>executed</b>: how many times the generated {@code handler$...} method actually ran
 *       during the session. Injected but never executed means the target method was never
 *       reached in the measured window; that is a different fact from a dead injection point
 *       and is reported as one.</li>
 * </ul>
 *
 * <p>Everything here is reflective and best-effort. The agent must never be able to turn a
 * successful launch into a failed one: if Mixin's shape changes, the counter reports
 * {@code errors} and the launch continues. Enabled only by {@code -Dforbric.injectionLedger=1}
 * (or {@code FORBRIC_INJECTION_LEDGER=1}); with the switch absent the transformer is not even
 * installed, so an ordinary launch is unchanged.
 */
public final class InjectionLedger {
    /** Bumped if the JSON shape changes incompatibly; readers must check it. */
    public static final int SCHEMA = 1;

    public static final String ROWS_FILE = "injection-ledger.jsonl";
    public static final String SUMMARY_FILE = "injection-ledger-summary.json";
    public static final String PROPERTY = "forbric.injectionLedger";
    public static final String ENVIRONMENT = "FORBRIC_INJECTION_LEDGER";

    private static final String SELF = "dev/forbric/startupagent/InjectionLedger";
    /** The selector {@code MixinHookDisable} writes when it neutralises an injector. */
    private static final String DISABLED_MARKER = "forbric$disabled$injector";

    private static final Object LOCK = new Object();
    private static final AtomicLong SEQ = new AtomicLong();
    private static final AtomicLong POST_INJECT = new AtomicLong();
    private static final AtomicLong ERRORS = new AtomicLong();

    /** Target-method execution flags. Keyed targetClass + '|' + handlerMethodName. */
    private static final int MAX_SITES = 1 << 16;
    private static final java.util.concurrent.atomic.AtomicLongArray SITE_HITS =
            new java.util.concurrent.atomic.AtomicLongArray((MAX_SITES + 63) / 64);
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_SITE =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final Map<String, Integer> SITE_IDS = new ConcurrentHashMap<>();

    /** Injection row key -> the generated callback method names that belong to it. */
    private static final Map<String, Set<String>> ROW_CALLBACKS = new ConcurrentHashMap<>();

    /** Number of target-method entries observed (the runtime side of the counter's cost). */
    private static final LongAdder RAN_CALLS = new LongAdder();

    /** Injection identity -> aggregate. Identity is mixin|handler|injector|targetClass. */
    private static final Map<String, Row> ROWS = new LinkedHashMap<>();

    private static volatile boolean enabled;
    private static Path stateDir;
    private static Path rowsFile;
    private static Path summaryFile;
    private static BufferedWriter rowsWriter;
    private static long startNanos;
    private static String gameDirText = "";
    private static volatile boolean errorPrinted;

    private InjectionLedger() {}

    // ------------------------------------------------------------------ enable / disable

    /**
     * Reads the switch. Returns true when the ledger is enabled.
     *
     * <p>Enabled is checked before any transformer is installed, so the cost when off is this
     * method plus one property lookup at premain.
     */
    public static boolean initialise(String agentArgs) {
        if (!requested()) {
            return false;
        }
        try {
            Path dir = resolveGameDir(agentArgs);
            stateDir = dir.resolve(".forbric");
            Files.createDirectories(stateDir);
            rowsFile = stateDir.resolve(ROWS_FILE);
            summaryFile = stateDir.resolve(SUMMARY_FILE);
            gameDirText = dir.toString();
            rowsWriter = Files.newBufferedWriter(rowsFile, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            startNanos = System.nanoTime();
            enabled = true;
            synchronized (LOCK) {
                rowsWriter.write("{\"schema\":" + SCHEMA + ",\"kind\":\"start\""
                        + ",\"startedAt\":" + quote(Instant.now().toString())
                        + ",\"gameDir\":" + quote(gameDirText)
                        + ",\"pid\":" + ProcessHandle.current().pid() + "}\n");
                rowsWriter.flush();
            }
            return true;
        } catch (Throwable t) {
            enabled = false;
            noise("initialise", t);
            return false;
        }
    }

    private static boolean requested() {
        String property = System.getProperty(PROPERTY);
        if (property != null) {
            String p = property.trim();
            return !p.isEmpty() && !"0".equals(p) && !"false".equalsIgnoreCase(p) && !"off".equalsIgnoreCase(p);
        }
        String env = System.getenv(ENVIRONMENT);
        if (env != null) {
            String e = env.trim();
            return !e.isEmpty() && !"0".equals(e) && !"false".equalsIgnoreCase(e) && !"off".equalsIgnoreCase(e);
        }
        return false;
    }

    private static Path resolveGameDir(String agentArgs) {
        if (agentArgs != null && !agentArgs.isBlank()) {
            try {
                return Path.of(agentArgs.trim()).toAbsolutePath().normalize();
            } catch (Throwable ignored) {
                // fall through
            }
        }
        String property = System.getProperty("forbric.startup.gameDir");
        if (property != null && !property.isBlank()) {
            try {
                return Path.of(property).toAbsolutePath().normalize();
            } catch (Throwable ignored) {
                // fall through
            }
        }
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ Mixin entry point

    /**
     * Called from the prepended hook at the entry of
     * {@code org.spongepowered.asm.mixin.injection.struct.InjectionInfo.isValid()}.
     *
     * <p>Mixin drops an injector whose selector resolved zero targets before {@code postInject},
     * so without this hook every disabled hook would be absent from the ledger rather than
     * visible as a zero. That absence is exactly what would let "disabled by us" and "never
     * applied by Mixin" look the same. Invalid injectors are recorded here with
     * {@code valid=false}; valid ones are recorded by {@code postInject} as before.
     */
    public static void onIsValid(Object info) {
        if (!enabled || info == null) {
            return;
        }
        try {
            Class<?> infoClass = info.getClass();
            Object selectors = field(infoClass, "targets").get(info);
            int selected = selectors == null ? 0 : (Integer) invoke(
                    method(selectors.getClass(), "size"), selectors);
            Object points = field(infoClass, "injectionPoints").get(info);
            int injectionPoints = points instanceof List<?> list ? list.size() : 0;
            if (selected > 0 && injectionPoints > 0) {
                return; // valid: postInject records it once, after the callbacks are counted
            }
            record(info, false);
        } catch (Throwable t) {
            errorsOnce("isValid", t);
        }
    }

    /**
     * Called from the prepended hook at the entry of
     * {@code InjectionInfo.addCallbackInvocation(MethodNode)}.
     *
     * <p>The argument is the generated {@code handler$...} method Mixin will call from the target
     * method. Counting its execution is the only measurement that separates "the injection point
     * matched" from "the callback actually ran": a HEAD callback may cancel the target method, so
     * instrumenting the target body would report a working hook as never executed.
     */
    public static void onCallbackInvocation(Object info, Object methodNode) {
        if (!enabled || info == null || !(methodNode instanceof MethodNode method)) {
            return;
        }
        try {
            String targetClass = targetClassName(info);
            String key = targetClass + "|" + method.name;
            if (!SITE_IDS.containsKey(key)) {
                int site = NEXT_SITE.getAndIncrement();
                if (site < MAX_SITES && SITE_IDS.putIfAbsent(key, site) == null) {
                    instrumentTarget(method, site);
                }
            }
            ROW_CALLBACKS.computeIfAbsent(rowKey(info), k -> ConcurrentHashMap.newKeySet())
                    .add(method.name);
        } catch (Throwable t) {
            errorsOnce("callback", t);
        }
    }

    /**
     * Called from the prepended hook at the entry of
     * {@code org.spongepowered.asm.mixin.injection.struct.InjectionInfo.postInject()}.
     *
     * <p>Entry, not exit, on purpose: the method's validation can throw and end the launch, and
     * the facts recorded here (callback count, targets) are already final at entry. A launch that
     * dies later still leaves the rows that were observed.
     */
    public static void onPostInject(Object info) {
        if (!enabled || info == null) {
            return;
        }
        try {
            POST_INJECT.incrementAndGet();
            Class<?> infoClass = info.getClass();
            int callbacks = (Integer) invoke(method(infoClass, "getInjectedCallbackCount"), info);
            String handler = (String) invoke(method(infoClass, "getMethodName"), info);
            Object handlerNode = invoke(method(infoClass, "getMethod"), info);
            String handlerDesc = handlerNode == null ? "" : stringField(handlerNode, "desc");
            Object annotation = invoke(method(infoClass, "getAnnotationNode"), info);
            String injector = annotation == null ? "" : stringField(annotation, "desc");
            boolean disabledMarker = annotation != null && hasDisabledMarker(annotation);

            Object context = invoke(method(infoClass, "getMixin"), info);
            Class<?> contextClass = context.getClass();
            String mixinClass = (String) invoke(method(contextClass, "getClassName"), context);
            String targetClass = (String) invoke(method(contextClass, "getTargetClassName"), context);

            String key = mixinClass + "|" + handler + "|" + handlerDesc + "|" + injector + "|" + targetClass;
            List<String> handlers = new ArrayList<>(ROW_CALLBACKS.getOrDefault(key, Set.of()));
            if (callbacks > 0 && handlers.isEmpty()) {
                // Injected but Mixin recorded no callback method: the count is real, whether the
                // callback body ran cannot be observed. Never reported as zero.
                handlers.add("<runtime-unobservable>");
            }
            synchronized (LOCK) {
                Row row = ROWS.get(key);
                if (row == null) {
                    row = new Row(key, mixinClass, handler, handlerDesc, injector, targetClass, true);
                    ROWS.put(key, row);
                }
                row.callbacks += callbacks;
                row.disabledMarker = row.disabledMarker || disabledMarker;
                row.handlers.addAll(handlers);
                row.observations++;
                writeRow(row, callbacks, List.of(), handlers);
            }
        } catch (Throwable t) {
            errorsOnce("record", t);
        }
    }

    private static void record(Object info, boolean valid) {
        try {
            Class<?> infoClass = info.getClass();
            String handler = (String) invoke(method(infoClass, "getMethodName"), info);
            Object handlerNode = invoke(method(infoClass, "getMethod"), info);
            String handlerDesc = handlerNode == null ? "" : stringField(handlerNode, "desc");
            Object annotation = invoke(method(infoClass, "getAnnotationNode"), info);
            String injector = annotation == null ? "" : stringField(annotation, "desc");
            boolean disabledMarker = annotation != null && hasDisabledMarker(annotation);
            Object context = invoke(method(infoClass, "getMixin"), info);
            Class<?> contextClass = context.getClass();
            String mixinClass = (String) invoke(method(contextClass, "getClassName"), context);
            String targetClass = (String) invoke(method(contextClass, "getTargetClassName"), context);
            String key = mixinClass + "|" + handler + "|" + handlerDesc + "|" + injector + "|"
                    + targetClass + "|" + (valid ? "valid" : "invalid");
            synchronized (LOCK) {
                Row row = ROWS.get(key);
                if (row == null) {
                    row = new Row(key, mixinClass, handler, handlerDesc, injector, targetClass, valid);
                    ROWS.put(key, row);
                }
                row.disabledMarker = row.disabledMarker || disabledMarker;
                row.observations++;
                writeRow(row, 0, List.of(), List.of());
            }
        } catch (Throwable t) {
            errorsOnce("record-invalid", t);
        }
    }

    /** Called from the prepended hook of each instrumented target method. */
    public static void ran(int site) {
        if (site < 0 || site >= MAX_SITES) {
            return;
        }
        int word = site >>> 6;
        long bit = 1L << (site & 63);
        if ((SITE_HITS.get(word) & bit) == 0) {
            SITE_HITS.getAndUpdate(word, value -> value | bit);
            RAN_CALLS.increment();
        }
    }

    private static String targetClassName(Object info) throws ReflectiveOperationException {
        Object context = invoke(method(info.getClass(), "getMixin"), info);
        return (String) invoke(method(context.getClass(), "getTargetClassName"), context);
    }

    /** The identity a row is aggregated under; used before postInject by the callback hook. */
    private static String rowKey(Object info) throws ReflectiveOperationException {
        Class<?> infoClass = info.getClass();
        String handler = (String) invoke(method(infoClass, "getMethodName"), info);
        Object handlerNode = invoke(method(infoClass, "getMethod"), info);
        String handlerDesc = handlerNode == null ? "" : stringField(handlerNode, "desc");
        Object annotation = invoke(method(infoClass, "getAnnotationNode"), info);
        String injector = annotation == null ? "" : stringField(annotation, "desc");
        Object context = invoke(method(infoClass, "getMixin"), info);
        Class<?> contextClass = context.getClass();
        String mixinClass = (String) invoke(method(contextClass, "getClassName"), context);
        String targetClass = (String) invoke(method(contextClass, "getTargetClassName"), context);
        return mixinClass + "|" + handler + "|" + handlerDesc + "|" + injector + "|" + targetClass;
    }

    /**
     * True when the injector Mixin actually parsed still carries this project's disable marker as
     * its selector.
     *
     * <p>That is the difference between "zero callbacks because we neutralised it" and "zero
     * callbacks because its injection point matched nothing". Without this flag a disabled hook's
     * zero and a silent hole's zero would look identical, and the check would lie.
     */
    private static boolean hasDisabledMarker(Object annotation) throws ReflectiveOperationException {
        Object values = field(annotation.getClass(), "values").get(annotation);
        if (!(values instanceof List<?> list)) {
            return false;
        }
        for (int i = 0; i + 1 < list.size(); i += 2) {
            if (!"method".equals(list.get(i))) {
                continue;
            }
            Object value = list.get(i + 1);
            if (value instanceof List<?> selectors) {
                for (Object selector : selectors) {
                    if (DISABLED_MARKER.equals(String.valueOf(selector))) {
                        return true;
                    }
                }
            } else if (DISABLED_MARKER.equals(String.valueOf(value))) {
                return true;
            }
        }
        return false;
    }

    private static void errorsOnce(String where, Throwable t) {
        ERRORS.incrementAndGet();
        if (!errorPrinted) {
            errorPrinted = true;
            noise(where, t);
        }
    }

    private static MethodNode targetMethod(Object target) throws ReflectiveOperationException {
        Object methodNode = field(target.getClass(), "method").get(target);
        return methodNode instanceof MethodNode mn ? mn : null;
    }

    /** Adds a counter at the first instruction of a target method that received callbacks. */
    private static boolean instrumentTarget(MethodNode method, int site) {
        if (method.instructions == null || method.instructions.size() == 0) {
            return false;
        }
        InsnList prefix = new InsnList();
        prefix.add(new LdcInsnNode(site));
        prefix.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "ran",
                "(I)V", false));
        method.instructions.insert(prefix);
        if (method.maxStack < 1) {
            method.maxStack = 1;
        }
        return true;
    }

    // ------------------------------------------------------------------ output

    private static void writeRow(Row row, int callbacks, List<String> targets, List<String> handlers)
            throws IOException {
        if (rowsWriter == null) {
            return;
        }
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"schema\":").append(SCHEMA);
        sb.append(",\"seq\":").append(SEQ.incrementAndGet());
        sb.append(",\"atMillis\":").append((System.nanoTime() - startNanos) / 1_000_000L);
        sb.append(",\"mixin\":").append(quote(row.mixin));
        sb.append(",\"handler\":").append(quote(row.handler));
        sb.append(",\"handlerDesc\":").append(quote(row.handlerDesc));
        sb.append(",\"injector\":").append(quote(row.injector));
        sb.append(",\"target\":").append(quote(row.target));
        sb.append(",\"valid\":").append(row.valid);
        sb.append(",\"callbacks\":").append(callbacks);
        sb.append(",\"disabledMarker\":").append(row.disabledMarker);
        sb.append(",\"targetMethods\":").append(array(targets));
        sb.append(",\"handlers\":").append(array(handlers));
        sb.append('}').append('\n');
        rowsWriter.write(sb.toString());
        rowsWriter.flush();
    }

    /**
     * Writes the aggregate summary and closes the row stream. Called by a shutdown hook, so a
     * clean exit leaves one file that is cheap to read; a killed process still leaves the
     * flushed JSONL rows.
     */
    public static void writeSummary() {
        if (!enabled) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder(8192);
            synchronized (LOCK) {
                sb.append('{');
                sb.append("\"schema\":").append(SCHEMA);
                sb.append(",\"kind\":\"summary\"");
                sb.append(",\"generatedAt\":").append(quote(Instant.now().toString()));
                sb.append(",\"gameDir\":").append(quote(gameDirText));
                sb.append(",\"elapsedMillis\":").append((System.nanoTime() - startNanos) / 1_000_000L);
                sb.append(",\"postInjectCalls\":").append(POST_INJECT.get());
                sb.append(",\"targetEntries\":").append(RAN_CALLS.sum());
                sb.append(",\"errors\":").append(ERRORS.get());
                sb.append(",\"rows\":[");
                boolean first = true;
                for (Row row : ROWS.values()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    long executed = -1;
                    if (!row.handlers.contains("<runtime-unobservable>")) {
                        executed = 0;
                        for (String handlerName : row.handlers) {
                            Integer site = SITE_IDS.get(row.target + "|" + handlerName);
                            if (site != null) {
                                long bit = 1L << (site & 63);
                                if ((SITE_HITS.get(site >>> 6) & bit) != 0) {
                                    executed = 1;
                                    break;
                                }
                            }
                        }
                    }
                    sb.append('{');
                    sb.append("\"mixin\":").append(quote(row.mixin));
                    sb.append(",\"handler\":").append(quote(row.handler));
                    sb.append(",\"handlerDesc\":").append(quote(row.handlerDesc));
                    sb.append(",\"injector\":").append(quote(row.injector));
                    sb.append(",\"target\":").append(quote(row.target));
                    sb.append(",\"valid\":").append(row.valid);
                    sb.append(",\"callbacks\":").append(row.callbacks);
                    sb.append(",\"disabledMarker\":").append(row.disabledMarker);
                    sb.append(",\"observations\":").append(row.observations);
                    sb.append(",\"targetMethods\":").append(array(new ArrayList<>(row.targetMethods)));
                    sb.append(",\"handlers\":").append(array(new ArrayList<>(row.handlers)));
                    sb.append(",\"executed\":").append(executed);
                    sb.append('}');
                }
                sb.append("]}");
                Files.writeString(summaryFile, sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                if (rowsWriter != null) {
                    rowsWriter.write("{\"schema\":" + SCHEMA + ",\"kind\":\"end\",\"atMillis\":"
                            + ((System.nanoTime() - startNanos) / 1_000_000L) + ",\"rows\":"
                            + ROWS.size() + ",\"errors\":" + ERRORS.get() + "}\n");
                    rowsWriter.flush();
                    rowsWriter.close();
                    rowsWriter = null;
                }
            }
        } catch (Throwable t) {
            noise("summary", t);
        }
    }

    /** Exposed for the harness: the directory the ledger writes to, or null when disabled. */
    public static String stateDirectory() {
        return stateDir == null ? null : stateDir.toString();
    }

    // ------------------------------------------------------------------ reflection helpers

    private static Method method(Class<?> type, String name) throws NoSuchMethodException {
        Class<?> c = type;
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name + " on " + type.getName());
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> c = type;
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + type.getName());
    }

    private static Object invoke(Method method, Object receiver) throws ReflectiveOperationException {
        return method.invoke(receiver);
    }

    private static String stringField(Object receiver, String name) throws ReflectiveOperationException {
        Object value = field(receiver.getClass(), name).get(receiver);
        return value == null ? "" : value.toString();
    }

    private static String array(List<String> values) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(quote(values.get(i)));
        }
        return sb.append(']').toString();
    }

    static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static void noise(String where, Throwable t) {
        try {
            System.err.println("[forbric-injection-ledger] " + where + " failed: " + t);
        } catch (Throwable ignored) {
            // The ledger is diagnostic; it must never abort a launch.
        }
    }

    private static final class Row {
        final String key;
        final String mixin;
        final String handler;
        final String handlerDesc;
        final String injector;
        final String target;
        final boolean valid;
        int callbacks;
        int observations;
        boolean disabledMarker;
        final Set<String> targetMethods = new java.util.LinkedHashSet<>();
        final Set<String> handlers = new java.util.LinkedHashSet<>();

        Row(String key, String mixin, String handler, String handlerDesc, String injector, String target,
                boolean valid) {
            this.key = key;
            this.mixin = mixin;
            this.handler = handler;
            this.handlerDesc = handlerDesc;
            this.injector = injector;
            this.target = target;
            this.valid = valid;
        }
    }
}
