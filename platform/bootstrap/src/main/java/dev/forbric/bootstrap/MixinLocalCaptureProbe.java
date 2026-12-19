package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

/**
 * Re-resolves a positional local capture against the local variables the <b>host</b> method actually has, and
 * rewrites the capture as MixinExtras {@code @Local(index = ...)} so it no longer depends on slot arithmetic.
 *
 * <h2>The class of defect this repairs</h2>
 * A Fabric mixin may write:
 *
 * <pre>
 *   &#64;Inject(method = "startUseItem", at = &#64;At(value = "INVOKE", target = "...ItemStack;isEmpty()Z",
 *            ordinal = 1), locals = LocalCapture.CAPTURE_FAILHARD)
 *   private void rightClickAir(CallbackInfo ci, InteractionHand[] hands, int i, int j,
 *           InteractionHand hand, ItemStack heldItem)
 * </pre>
 *
 * {@code CAPTURE_FAILHARD} takes the target method's non-null locals from the first non-argument slot upward
 * and matches them <b>positionally</b> against the handler's trailing parameters. If the host class has one
 * extra local of a type the handler never mentions, every later capture moves one slot and Mixin aborts the
 * whole client with {@code LVT ... has incompatible changes} — a wrong slot is not detected by anything.
 *
 * <p>The divergence is visible at conversion time, because it is a difference between the class the mod was
 * written for (Fabric's game jar) and the class Mixin is about to receive (NeoForge's patched jar). This pass
 * therefore computes the local list Mixin itself would see at each injection point, from the host class, and
 * re-expresses the intended capture as an exact slot.
 *
 * <h2>The rule</h2>
 * Let {@code E} be the handler's declared capture sequence (its trailing parameters) and {@code A} the host's
 * non-null locals at the injection point, in slot order, starting at the first non-argument slot — i.e. exactly
 * Mixin's {@code Available} list. Then:
 *
 * <ol>
 *   <li>{@code A} starts with {@code E}: positional capture is already correct. <b>Nothing is touched.</b></li>
 *   <li>Otherwise, find every <b>order-preserving embedding</b> of {@code E} in {@code A} with exact type
 *       equality (the same test MixinExtras applies to {@code @Local}). If exactly one exists, it is the
 *       intended mapping — an insertion of a local of a type {@code E} never mentions cannot be aligned any
 *       other way — and each capture parameter is rewritten to {@code @Local(index = <host slot>)}.</li>
 *   <li>If there is <b>no</b> order-preserving embedding, the host did not only insert a local, it also moved
 *       the ones the handler names (NeoForge's patches rewrite bodies). Fall back to the rule MixinExtras'
 *       own implicit {@code @Local(type)} applies: each declared capture type must name <b>exactly one</b>
 *       local in scope. If so, that local is the intended one and the same rewrite applies; this is a proof
 *       by uniqueness, not a positional guess.</li>
 *   <li>More than one order-preserving embedding, or a declared type that is absent/not unique in the
 *       fallback, means the intended local is not provable: refuse.</li>
 * </ol>
 *
 * <p>A refusal is <b>loud and keeps the launch alive</b>: the {@code @Inject} is neutralised with
 * {@link MixinHookDisable#disableInjector} (selector that names no method, {@code require}/{@code expect} 0,
 * reason recorded in {@code forbricDisabled}) and reported at ERROR. Leaving {@code CAPTURE_FAILHARD} in place
 * would abort the game at apply time, and pinning a guess would bind the handler to a wrong object — a dead
 * hook is the least harmful of the three.
 *
 * <h2>How the local list is computed, and why it can be trusted</h2>
 * Mixin's {@code Locals.getLocalsAt} simulates stores and stack-map frames, preferring a real
 * {@code LocalVariableTable} row for a slot and falling back to an analyzer-generated table for slots the LVT
 * does not describe (Mojang strips some rows). This pass reproduces that: an ASM {@link Analyzer} over the
 * host method gives the live slots at the injection instruction, while a real LVT row covering that
 * instruction overrides the analyzer's type for its slot. Measured on the host's
 * {@code Minecraft.startUseItem()V} at {@code ItemStack.isEmpty} ordinal 1, this yields exactly the
 * {@code Available} list Mixin printed at apply time:
 *
 * <pre>
 *   [InteractionHand[], I, I, InteractionHand, InputEvent$InteractionKeyMappingTriggered, ItemStack]
 * </pre>
 *
 * <p>The same method in the unpatched 26.2 jar yields
 * {@code [InteractionHand[], I, I, InteractionHand, ItemStack]}, so the one extra local is an insertion of a
 * type the handler never declares, and the unique embedding is the one NeoForge shifted.
 *
 * <h2>Which method a name-only selector names, and why its return type matters</h2>
 * A selector without a descriptor is not ambiguous to Mixin: a {@code MemberInfo} configured for member
 * selection has {@code maxMatchCount == 1}, so Mixin takes the <b>first same-name method in the target
 * class's declaration order</b>. This pass therefore resolves the selector the same way instead of refusing
 * to analyse a name with several overloads (a dependency patch that adds an overload is exactly the case
 * here: NeoForge's {@code Player} patch adds {@code getDestroySpeed(BlockState, BlockPos)} and turns the
 * one-argument method into a delegation whose body no longer has the {@code float} local a Fabric-era
 * handler captures at {@code RETURN}).
 *
 * <p>Because Mixin derives the callback type from the target's return type ({@code CallbackInfo} for
 * {@code void}, {@code CallbackInfoReturnable} otherwise), the handler's callback kind <b>implies</b> a
 * return type. If the picked overload cannot carry that callback kind, the selector is required to the
 * unique same-name overload that can; if no overload can, the hook is neutralised loudly — no Mixin
 * descriptor could ever match it, so leaving it in place only defers a fatal apply.
 *
 * <p>The same resolution applies to a name-only selector whose pick carries the handler's callback kind but
 * not its argument list: a dependency patch can add an overload <em>in front of</em> the vanilla method (the
 * measured case is NeoForge's {@code ModelBlockRenderer} patch, which adds a five-argument
 * {@code shouldRenderFace} before the four-argument one a Fabric-era handler declares). The handler's own
 * argument list identifies the intended overload, so the selector is required to it; leaving the name-only
 * form in place produces {@code Invalid descriptor} at apply time. This selector decision is made for every
 * {@code @Inject}, capture or not; only the local-capture half below needs {@code locals = CAPTURE_*}.
 *
 * <h2>What it does not do</h2>
 * It only decides what the host bytecode proves. Multiple target selectors that disagree, {@code @Slice},
 * {@code @At} shift/by, {@code @At} kinds other than HEAD/RETURN/TAIL/INVOKE/INVOKE_ASSIGN/FIELD, a handler
 * whose base arguments are not the target's argument list, or a target class that cannot be analysed are all
 * left exactly as the mod wrote them (with a reason in the log): those are other passes' questions, and
 * silently neutralising a hook this pass does not understand would disable working mods.
 *
 * <h2>Default</h2>
 * On. {@code -Dforbric.bootstrap.mixinLocalCapture=off} disables it.
 */
final class MixinLocalCaptureProbe {

    static final String PROP = "forbric.bootstrap.mixinLocalCapture";
    private static final String OFF = "off";

    private static final String CI = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CIR =
            "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";

    record Entry(String className, byte[] bytes, String note) {}

    /**
     * One local in scope at an injection point: the JVM slot, its LVT name (when the host method
     * has a row for it) and its descriptor type.
     */
    private record LocalSlot(int slot, String name, String desc) {}

    /** A capture parameter to pin: which handler parameter, its declared type, and the host slot. */
    private record Pinned(int parameterIndex, String type, int slot) {}

    /** A name-based capture that was derived to a host slot: {@code @Local(name)} -> {@code @Local(index)}. */
    record DerivedLocal(int parameterIndex, String type, int slot, String name) {}

    /**
     * The decision for every {@code @Local(name = ...)} on one injector.
     *
     * @param verdict {@code resolves} (nothing to do), {@code derived} (the name is absent and the
     *                type uniquely identifies the local), {@code unresolved} (no derivation is
     *                provable, so the annotation is left exactly as the mod wrote it), or
     *                {@code notmodelled} (this pass cannot place the injection point, so it makes no
     *                claim)
     * @param fact    the measured sentence, written into the log and the decision ledger
     * @param derived the captures to rewrite, empty unless {@code verdict} is {@code derived}
     */
    record NameDecision(String verdict, String fact, List<DerivedLocal> derived) {
        static NameDecision resolves() {
            return new NameDecision("resolves", "", List.of());
        }

        static NameDecision notModelled(String fact) {
            return new NameDecision("notmodelled", fact, List.of());
        }

        static NameDecision unresolved(String fact) {
            return new NameDecision("unresolved", fact, List.of());
        }
    }

    private MixinLocalCaptureProbe() {}

    private static boolean enabled() {
        String value = System.getProperty(PROP);
        return value == null || !(OFF.equalsIgnoreCase(value) || "false".equalsIgnoreCase(value));
    }

    static List<Entry> build(JarContents jar, java.nio.file.Path overlayRoot, String modId, List<String> configNames) {
        List<Entry> out = new ArrayList<>();

        if (!enabled() || configNames == null || configNames.isEmpty()) {
            return out;
        }

        for (String configName : configNames) {
            byte[] configBytes;

            try {
                configBytes = jar.readFile(configName);
            } catch (IOException unreadable) {
                continue;
            }

            if (configBytes == null) {
                continue;
            }

            Object parsed;

            try {
                parsed = Json.parse(new String(configBytes, StandardCharsets.UTF_8));
            } catch (Throwable t) {
                continue;
            }

            if (!(parsed instanceof Map<?, ?> raw)) {
                continue;
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) raw;
            String pkg = Json.optString(config, "package");
            pkg = pkg == null ? "" : pkg.replace('.', '/') + "/";

            for (String listName : List.of("mixins", "client", "server")) {
                if (!(config.get(listName) instanceof List<?> names)) {
                    continue;
                }

                for (Object name : names) {
                    if (!(name instanceof String mixinName)) {
                        continue;
                    }

                    try {
                        Entry entry = buildOne(jar, overlayRoot, modId, configName, pkg, mixinName);

                        if (entry != null) {
                            out.add(entry);
                        }
                    } catch (Throwable t) {
                        Trace.error("mixin-local-capture: " + mixinName + " of " + modId + " left untouched ("
                                + t + ")");
                    }
                }
            }
        }

        return out;
    }

    private static Entry buildOne(JarContents jar, java.nio.file.Path overlayRoot, String modId,
            String configName, String pkg, String mixinName) throws IOException {
        String internal = pkg + mixinName.replace('.', '/');
        byte[] original = OverlayView.read(jar, overlayRoot, internal);

        if (original == null) {
            return null;
        }

        ClassNode node = new ClassNode();
        new org.objectweb.asm.ClassReader(original).accept(node, 0);

        List<String> notes = new ArrayList<>();

        for (MethodNode method : node.methods) {
            for (AnnotationNode inject : findInjects(method)) {
                try {
                    String note = repair(node, method, inject, internal, configName, modId);

                    if (note != null) {
                        notes.add(note);
                    }
                } catch (Throwable t) {
                    Trace.error("mixin-local-capture: " + internal + "#" + method.name + " of " + modId
                            + " left untouched (" + t + ")", t);
                }
            }

            // MixinExtras sugar captures are not `locals = CAPTURE_*`: they are parameter
            // annotations on any injector kind (the measured one is a @WrapOperation). They are
            // decided from the same host LVT, so the same pass owns them.
            for (AnnotationNode injector : findInjectors(method)) {
                try {
                    String note = repairNameCaptures(node, method, injector, internal, configName, modId);

                    if (note != null) {
                        notes.add(note);
                    }
                } catch (Throwable t) {
                    Trace.error("mixin-local-capture: " + internal + "#" + method.name + " of " + modId
                            + " left its name-based capture untouched (" + t + ")", t);
                }
            }
        }

        if (notes.isEmpty()) {
            return null;
        }

        org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(
                org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        byte[] bytes = writer.toByteArray();
        Trace.info("mixin-local-capture: rewrote " + internal + " for the overlay (" + original.length
                + " -> " + bytes.length + " bytes): " + notes);
        return new Entry(internal + ".class", bytes, String.join("; ", notes));
    }

    /**
     * Decides one capture injector: pins it, leaves it, or neutralises it. Returns a short note for the
     * overlay line, or {@code null} when the class did not change.
     */
    private static String repair(ClassNode mixin, MethodNode handler, AnnotationNode inject, String internal,
            String configName, String modId) {
        String where = modId + " / " + internal + "#" + handler.name;

        if (hasSugarParameter(handler)) {
            // The trailing parameters are not a positional capture sequence: MixinExtras removes its
            // sugar parameters before Mixin builds the callback. Re-resolving the class file's list
            // would rewrite a parameter that is not one, so the name-based path owns this handler.
            Trace.info("mixin-local-capture: " + where + " carries MixinExtras sugar parameters; the"
                    + " positional capture is left to the name-based rule");
            return null;
        }

        List<String> selectors = selectors(inject);

        if (selectors.size() != 1) {
            Trace.info("mixin-local-capture: " + where + " declares " + selectors.size()
                    + " target selectors; capture resolution needs exactly one, left untouched");
            return null;
        }

        String selector = selectors.get(0);

        if (hasValue(inject, "slice")) {
            Trace.info("mixin-local-capture: " + where + " uses @Slice; the injection range is not"
                    + " reconstructed here, left untouched");
            return null;
        }

        List<AnnotationNode> ats = ats(inject);

        if (ats.isEmpty()) {
            Trace.info("mixin-local-capture: " + where + " declares no @At; left untouched");
            return null;
        }

        String targetInternal;

        try {
            targetInternal = targetInternalName(mixin);
        } catch (Throwable t) {
            Trace.info("mixin-local-capture: " + where + " (" + t.getMessage() + "); left untouched");
            return null;
        }

        GameClassSources.Source game = GameClassSources.resolve();

        if (game == null) {
            Trace.info("mixin-local-capture: " + where + " - the game's class files could not be located ("
                    + String.join("; ", GameClassSources.attempts()) + "); left untouched");
            return null;
        }

        ClassNode target;

        try {
            target = GameClassNodes.read(game, targetInternal.replace('/', '.'));
        } catch (Throwable t) {
            Trace.info("mixin-local-capture: " + where + " - target " + targetInternal + " unreadable (" + t
                    + "); left untouched");
            return null;
        }

        if (target == null) {
            Trace.info("mixin-local-capture: " + where + " - target " + targetInternal
                    + " not in the game class files; left untouched");
            return null;
        }

        List<String> params = paramTypes(handler.desc);
        int ciIndex = indexOfCi(params);

        if (ciIndex < 0) {
            Trace.info("mixin-local-capture: " + where + " has a capture but no CallbackInfo parameter;"
                    + " left untouched");
            return null;
        }

        Resolution resolution = resolveTarget(target, selector, params, ciIndex);

        if (resolution.refusal() != null) {
            return refuse(where, inject, resolution.refusal());
        }

        if (resolution.method() == null) {
            Trace.info("mixin-local-capture: " + where + " - the selector '" + selector
                    + "' resolves to no method of " + targetInternal + " this pass can analyse; left untouched");
            return null;
        }

        MethodNode targetMethod = resolution.method();
        String selectorPin = resolution.pin();
        List<String> targetArgs = paramTypes(targetMethod.desc);
        String pinned = null;

        if (selectorPin != null) {
            pinned = "the name-only selector '" + selector + "' is REQUIRED to '" + selectorPin
                    + "' because no Mixin callback descriptor can match the method it resolves to by name";
        }

        int firstCapture;

        if (ciIndex == 0) {
            firstCapture = 1 + targetArgs.size();
        } else if (ciIndex == targetArgs.size()) {
            // CallbackInfo immediately after the target's arguments. When it is also the last parameter
            // there are no captures at all; otherwise the captures follow it.
            firstCapture = ciIndex + 1;
        } else if (ciIndex == params.size() - 1) {
            firstCapture = targetArgs.size();
        } else {
            Trace.info("mixin-local-capture: " + where + " has its CallbackInfo at parameter " + ciIndex
                    + " of " + params.size() + ", which is neither the first, the last, nor immediately after"
                    + " the target's arguments; left untouched");
            return null;
        }

        boolean simple = simpleCallback(params, ciIndex);

        if (captureMode(inject) == null) {
            // The injector does not ask Mixin for the target's locals, so there is nothing to re-resolve
            // here; only the selector/handler-shape decision above applies, and it is applied by pinning
            // the selector when — and only when — Mixin's name-only pick cannot carry this handler.
            if (selectorPin == null) {
                return null;
            }

            pinSelector(inject, selectorPin);
            Trace.info("mixin-local-capture: " + where + " - " + pinned + " (it names "
                    + targetInternal + "." + targetMethod.name + targetMethod.desc + ")");
            return where + " selector required to \"" + selectorPin + "\" (" + pinned + ")";
        }

        if (!simple && !argumentsFit(params, ciIndex, targetArgs)) {
            Trace.info("mixin-local-capture: " + where + " handler arguments are not the target method's"
                    + " argument list; that is a handler-shape question, left untouched");
            return null;
        }

        if (firstCapture >= params.size()) {
            // No capture parameters for this pass to re-resolve, but the selector may still be one that
            // names a method whose return type cannot carry this handler. Requiring the analysed method
            // keeps the hook from dying at apply time.
            if (selectorPin == null) {
                return null;
            }

            pinSelector(inject, selectorPin);
            Trace.info("mixin-local-capture: " + where + " - " + pinned + " (it names "
                    + targetInternal + "." + targetMethod.name + targetMethod.desc + ")");
            return where + " selector required to \"" + selectorPin + "\" (" + pinned + ")";
        }

        List<String> expected = new ArrayList<>(params.subList(firstCapture, params.size()));
        int firstLocal = (targetMethod.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (String arg : targetArgs) {
            firstLocal += Type.getType(arg).getSize();
        }

        List<AbstractInsnNode> nodes = new ArrayList<>();
        String reason = null;

        for (AnnotationNode at : ats) {
            List<AbstractInsnNode> matched;

            try {
                matched = injectionNodes(targetMethod, at, targetInternal);
            } catch (Throwable t) {
                matched = null;
            }

            if (matched == null) {
                Trace.info("mixin-local-capture: " + where + " uses an @At this pass cannot place (value="
                        + atSpecValue(at) + "); left untouched");
                return null;
            }

            if (matched.isEmpty()) {
                reason = "the @At matches no instruction in " + targetInternal + "." + targetMethod.name
                        + targetMethod.desc;
                break;
            }

            nodes.addAll(matched);
        }

        if (reason != null) {
            return refuse(where, inject, reason);
        }

        // Compute the pinned slots at every injection point. All of them must agree, because one annotation
        // set serves them all.
        List<Pinned> agreed = null;
        String inserted = null;
        String rule = null;
        boolean shifted = false;
        List<String> availableText = new ArrayList<>();

        for (AbstractInsnNode node : nodes) {
            List<LocalSlot> available;

            try {
                available = availableLocals(target, targetMethod, node, firstLocal);
            } catch (Throwable t) {
                Trace.info("mixin-local-capture: " + where + " - the host method cannot be analysed at "
                        + targetInternal + "." + targetMethod.name + targetMethod.desc + " (" + t
                        + "); left untouched");
                return null;
            }

            if (available == null) {
                Trace.info("mixin-local-capture: " + where + " - no frame at the injection point in "
                        + targetInternal + "." + targetMethod.name + targetMethod.desc + "; left untouched");
                return null;
            }

            availableText.add(describe(available));

            boolean positional = startsWith(available, expected);

            if (positional) {
                List<Pinned> direct = new ArrayList<>();

                for (int i = 0; i < expected.size(); i++) {
                    direct.add(new Pinned(firstCapture + i, expected.get(i), available.get(i).slot()));
                }

                if (agreed == null) {
                    agreed = direct;
                } else if (!sameSlots(agreed, direct)) {
                    Trace.info("mixin-local-capture: " + where + " - its injection points need different"
                            + " local slots " + slotsOf(agreed) + " vs " + slotsOf(direct)
                            + "; left untouched");
                    return null;
                }

                continue;
            }

            shifted = true;
            List<int[]> embeddings = embeddings(available, expected);
            List<Pinned> pins;

            if (embeddings.isEmpty()) {
                // No order-preserving alignment: the host did not merely insert a local, it also moved the
                // ones the handler names (NeoForge's patches rewrite method bodies, not only append). Fall
                // back to the rule MixinExtras' own implicit @Local applies: each declared type must name
                // exactly one local in scope. That is a proof by uniqueness, not a guess.
                pins = typeUnique(available, expected, firstCapture);

                if (pins == null) {
                    return refuse(where, inject, "no order-preserving alignment of the handler's capture "
                            + expected + " exists in the host's locals " + describe(available)
                            + ", and the captured types are not each unique in scope ("
                            + duplicates(available, expected) + ")");
                }

                rule = "type-unique";
            } else if (embeddings.size() > 1) {
                StringBuilder candidates = new StringBuilder();

                for (int[] candidate : embeddings) {
                    if (candidates.length() > 0) {
                        candidates.append(" or ");
                    }

                    List<String> slots = new ArrayList<>();

                    for (int index : candidate) {
                        slots.add(Integer.toString(available.get(index).slot()));
                    }

                    candidates.append(slots);
                }

                return refuse(where, inject, "the handler's capture " + expected + " has " + embeddings.size()
                        + " order-preserving alignments in the host's locals " + describe(available)
                        + " - candidate slots " + candidates + " - so the intended local is not provable from"
                        + " the types: a local of a declared type straddles the insertion point");
            } else {
                int[] pick = embeddings.get(0);
                pins = new ArrayList<>();
                Set<Integer> chosen = new LinkedHashSet<>();
                rule = "insertion";

                for (int i = 0; i < pick.length; i++) {
                    pins.add(new Pinned(firstCapture + i, expected.get(i), available.get(pick[i]).slot()));
                    chosen.add(pick[i]);
                }

                if (inserted == null) {
                    List<String> extra = new ArrayList<>();

                    for (int i = 0; i < available.size(); i++) {
                        if (!chosen.contains(i)) {
                            extra.add(available.get(i).slot() + ":" + shortType(available.get(i).desc()));
                        }
                    }

                    inserted = extra.toString();
                }
            }

            if (agreed == null) {
                agreed = pins;
            } else if (!sameSlots(agreed, pins)) {
                Trace.info("mixin-local-capture: " + where + " - its injection points need different local"
                        + " slots " + slotsOf(agreed) + " vs " + slotsOf(pins) + "; left untouched");
                return null;
            }
        }

        if (!shifted) {
            if (selectorPin == null) {
                return null; // positional capture is already correct everywhere: nothing to change
            }

            // The capture needs no rewrite, but the selector must be required to the analysed method:
            // Mixin's name-only rule picks a different overload whose return type cannot carry this
            // handler, so without the pin the hook would die at apply time.
            pinSelector(inject, selectorPin);
            Trace.info("mixin-local-capture: " + where + " - " + pinned + " (it names "
                    + targetInternal + "." + targetMethod.name + targetMethod.desc + ")");
            return where + " selector required to \"" + selectorPin + "\" (" + pinned + ")";
        }

        if (agreed == null) {
            return null;
        }

        if (selectorPin != null) {
            pinSelector(inject, selectorPin);
            Trace.info("mixin-local-capture: " + where + " - " + pinned + " (it names "
                    + targetInternal + "." + targetMethod.name + targetMethod.desc + ")");
        }

        // Rewrite: replace `locals = CAPTURE_*` with a MixinExtras @Local(index = ...) on every capture.
        removeValue(inject, "locals");

        for (Pinned pin : agreed) {
            addLocalByIndex(handler, pin.parameterIndex(), pin.type(), pin.slot());
        }

        String note = handler.name + " pinned slots " + slotsOf(agreed) + " (was positional " + expected
                + ", host has " + availableText.get(0) + (inserted == null ? "" : ", inserted "
                + inserted) + ", rule=" + rule + ", " + configName + ")"
                + (selectorPin == null ? "" : ", selector required to \"" + selectorPin + "\"");
        Trace.info("mixin-local-capture: " + where + " at=" + atSummary(ats) + " target=" + targetInternal + "."
                + targetMethod.name + targetMethod.desc + " - positional capture " + expected
                + " replaced by @Local(index) " + slotsOf(agreed) + " (rule=" + rule + "); host locals at the"
                + " injection point " + availableText.get(0)
                + (inserted == null ? "" : ", not captured: " + inserted));
        return note;
    }

    /**
     * Neutralises the hook with a recorded reason and reports it at ERROR. Returns the note.
     */
    private static String refuse(String where, AnnotationNode inject, String reason) {
        String why = "local capture cannot be re-resolved: " + reason;
        MixinHookDisable.disableInjector(inject, why);
        Trace.error("mixin-local-capture: REFUSED " + where + " - " + why
                + "; the hook is neutralised so the launch continues (a dead hook is better than a wrong slot)");
        return where + " REFUSED (" + why + ")";
    }

    // ------------------------------------------------------------------------------------------
    // MixinExtras @Local(name = ...) captures: resolve by the host's real local names
    // ------------------------------------------------------------------------------------------

    /**
     * Decides every {@code @Local(name = ...)} of a candidate against the host method's real LVT.
     *
     * <p>Called by {@link MixinLayoutAnalysis} so the decision ledger can name the derivation; the
     * overlay builder calls the identical rule in {@link #repairNameCaptures}.
     *
     * @return {@code null} when the candidate has no name-based capture
     */
    static NameDecision decideNameCaptures(ClassNode target, MixinLayoutIndex.Candidate candidate) {
        if (target == null || candidate == null || candidate.localNameCaptures().isEmpty()) {
            return null;
        }

        for (MixinLayoutIndex.SliceSpec slice : candidate.slices()) {
            if (slice != null) {
                return NameDecision.notModelled("the injector declares a @Slice, so the injection range is"
                        + " not reconstructed here");
            }
        }

        return decideNameCaptures(target, target.name, candidate.selectors(), candidate.ats(),
                candidate.localNameCaptures());
    }

    /**
     * The shared rule. For each name-based capture:
     *
     * <ol>
     *   <li>the name resolves to a local of the declared type in scope at every injection point: the
     *       hook already works, nothing is claimed;</li>
     *   <li>the name exists somewhere in the target method but not at the injection point: the host
     *       moved the local out of scope (or the anchor moved); no rename can be concluded, so the
     *       hook is not provable and is reported unresolved;</li>
     *   <li>the name is absent from the whole target method <b>and</b> exactly one local of the
     *       declared type is in scope at every injection point (the same slot at all of them): the
     *       capture is <b>derived</b>, because that is precisely the local MixinExtras' own implicit
     *       {@code @Local(type)} rule would bind;</li>
     *   <li>otherwise: unresolved (zero or several same-typed locals, or a type that is not a
     *       concrete local type such as raw {@code LocalRef}).</li>
     * </ol>
     *
     * <p><b>Only a derivation is a licence to act.</b> An unresolved capture does not modify the
     * annotation: the hook is left exactly as the mod wrote it. The Mixin/MixinExtras path that ran
     * before this pass already handled it, so leaving it alone preserves that behaviour; turning
     * "I cannot conclude" into "disable this hook" is how a capability meant to <em>save</em> hooks
     * destroyed a working one (the loot source-map mixin, reverted in {@code b73ee1f}).
     */
    private static NameDecision decideNameCaptures(ClassNode target, String targetInternal,
            List<String> selectors, List<MixinLayoutIndex.AtSpec> ats,
            List<MixinLayoutIndex.LocalNameCapture> captures) {
        if (selectors.size() != 1) {
            return NameDecision.notModelled("the handler declares " + selectors.size()
                    + " target selectors; a name capture needs exactly one");
        }

        if (ats.isEmpty()) {
            return NameDecision.notModelled("the injector declares no @At");
        }

        for (MixinLayoutIndex.AtSpec at : ats) {
            if (at == null || (at.sliceId() != null && !at.sliceId().isEmpty())) {
                return NameDecision.notModelled("the injector uses an @At form this pass cannot place");
            }
        }

        String selector = selectors.get(0);
        MethodNode targetMethod = member(target, selector);

        if (targetMethod == null) {
            return NameDecision.notModelled("the selector '" + selector + "' binds no member of "
                    + targetInternal + " this pass can analyse");
        }

        int baseArgIndex = (targetMethod.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        int firstLocal = baseArgIndex;

        for (String arg : paramTypes(targetMethod.desc)) {
            firstLocal += Type.getType(arg).getSize();
        }

        List<AbstractInsnNode> nodes = new ArrayList<>();

        for (MixinLayoutIndex.AtSpec at : ats) {
            List<AbstractInsnNode> matched;
            try {
                matched = injectionNodes(targetMethod, at, targetInternal);
            } catch (Throwable t) {
                matched = null;
            }

            if (matched == null) {
                return NameDecision.notModelled("the injector uses an @At kind this pass does not place");
            }

            if (matched.isEmpty()) {
                return NameDecision.notModelled("the @At matches no instruction in " + targetInternal + "."
                        + targetMethod.name + targetMethod.desc);
            }

            nodes.addAll(matched);
        }

        String description = targetInternal + "." + targetMethod.name + targetMethod.desc;
        List<DerivedLocal> derived = new ArrayList<>();

        for (MixinLayoutIndex.LocalNameCapture capture : captures) {
            boolean erased = isRawLocalRef(capture.type());

            if (!erased && !concreteLocalType(capture.type())) {
                return NameDecision.unresolved("the capture for \"" + capture.name() + "\" declares "
                        + shortType(capture.type()) + ", which is not a concrete local type this pass can"
                        + " search for");
            }

            boolean resolves = true;
            Integer uniqueSlot = null;
            boolean unique = true;
            String notUnique = null;

            for (AbstractInsnNode node : nodes) {
                List<LocalSlot> locals;
                try {
                    locals = localsAt(target, targetMethod, node, capture.argsOnly() ? baseArgIndex : firstLocal,
                            capture.argsOnly(), firstLocal);
                } catch (Throwable t) {
                    return NameDecision.notModelled("the host method cannot be analysed at " + description
                            + " (" + t + ")");
                }

                if (locals == null) {
                    return NameDecision.notModelled("no frame at the injection point in " + description);
                }

                boolean named = false;

                for (LocalSlot local : locals) {
                    if (capture.name().equals(local.name())
                            && (erased || capture.type().equals(local.desc()))) {
                        named = true;
                        break;
                    }
                }

                if (named) {
                    continue;
                }

                resolves = false;

                if (erased) {
                    // A raw LocalRef's target type lives in the generic signature only. Without it no
                    // uniqueness can be computed, but the name check above still decided resolution.
                    continue;
                }

                List<LocalSlot> sameType = new ArrayList<>();

                for (LocalSlot local : locals) {
                    if (capture.type().equals(local.desc())) {
                        sameType.add(local);
                    }
                }

                if (sameType.size() != 1) {
                    unique = false;
                    notUnique = sameType.size() + " local(s) of type " + shortType(capture.type())
                            + " are in scope";
                } else if (uniqueSlot == null) {
                    uniqueSlot = sameType.get(0).slot();
                } else if (uniqueSlot != sameType.get(0).slot()) {
                    unique = false;
                    notUnique = "the injection points need different slots (" + uniqueSlot + " vs "
                            + sameType.get(0).slot() + ")";
                }
            }

            if (resolves) {
                continue;
            }

            if (erased) {
                return NameDecision.notModelled("the capture for \"" + capture.name() + "\" is a raw"
                        + " LocalRef whose target type is only in the generic signature; the name does not"
                        + " resolve and no type can be searched for");
            }

            if (nameExistsInMethod(targetMethod, capture, baseArgIndex, firstLocal)) {
                return NameDecision.unresolved("the local \"" + capture.name() + "\" exists in " + description
                        + " but is not in scope at the injection point"
                        + (capture.argsOnly() ? " (it is not one of the target's parameters)" : "")
                        + "; the host moved the local, so no rename can be concluded");
            }

            if (!unique) {
                return NameDecision.unresolved("the local \"" + capture.name() + "\" is absent from "
                        + description + " and " + notUnique + ", so the intended local is not identified"
                        + " by MixinExtras' implicit-type rule");
            }

            derived.add(new DerivedLocal(capture.parameterIndex(), capture.type(), uniqueSlot, capture.name()));
        }

        if (derived.isEmpty()) {
            return NameDecision.resolves();
        }

        return new NameDecision("derived", derivedFact(description, derived), List.copyOf(derived));
    }

    /** The one measured sentence that names the derivation, for the log and the ledger. */
    private static String derivedFact(String description, List<DerivedLocal> derived) {
        List<String> parts = new ArrayList<>();

        for (DerivedLocal d : derived) {
            parts.add("the host method " + description + " has no local named \"" + d.name() + "\"; exactly"
                    + " one " + shortType(d.type()) + " local is in scope at the injection point (slot "
                    + d.slot() + "), so the capture is derived as @Local(index=" + d.slot() + ") using the"
                    + " same uniqueness rule MixinExtras' implicit @Local(type) applies");
        }

        return String.join("; ", parts);
    }

    /** True when a local with this capture's name exists anywhere in the target method's LVT. */
    private static boolean nameExistsInMethod(MethodNode method, MixinLayoutIndex.LocalNameCapture capture,
            int baseArgIndex, int firstLocal) {
        if (method.localVariables == null || capture == null) {
            return false;
        }

        for (LocalVariableNode local : method.localVariables) {
            if (!capture.name().equals(local.name)) {
                continue;
            }

            if (!capture.argsOnly() || (local.index >= baseArgIndex && local.index < firstLocal)) {
                return true;
            }
        }

        return false;
    }

    /** A type this pass can search the LVT for: no Object, no raw {@code LocalRef}, no void. */
    private static boolean concreteLocalType(String descriptor) {
        if (descriptor == null || "V".equals(descriptor)) {
            return false;
        }

        return !"Ljava/lang/Object;".equals(descriptor) && !isRawLocalRef(descriptor);
    }

    /** A raw {@code LocalRef}: its target type is in the generic signature, not in the descriptor. */
    private static boolean isRawLocalRef(String descriptor) {
        return "Lcom/llamalad7/mixinextras/sugar/ref/LocalRef;".equals(descriptor);
    }

    /**
     * The member a selector names, exactly as Mixin's SINGLE quantifier does: a bare name picks the
     * first same-name member in classfile order, a descriptor binds that exact member.
     */
    private static MethodNode member(ClassNode target, String selector) {
        String name = selector;
        String desc = null;
        int paren = selector.indexOf('(');

        if (paren >= 0) {
            name = selector.substring(0, paren);
            desc = selector.substring(paren);
        }

        int dot = name.lastIndexOf('.');

        if (dot >= 0) {
            name = name.substring(dot + 1);
        }

        for (MethodNode method : target.methods) {
            if (method.name.equals(name) && (desc == null || method.desc.equals(desc))) {
                return method;
            }
        }

        return null;
    }

    /**
     * Repair the name-based captures of one injector (when, and only when, a derivation is provable),
     * reading the annotation from the mod's own class file and the locals from the host class.
     */
    private static String repairNameCaptures(ClassNode mixin, MethodNode handler, AnnotationNode injector,
            String internal, String configName, String modId) {
        List<MixinLayoutIndex.LocalNameCapture> captures = MixinLayoutIndex.localNameCaptures(handler);

        if (captures.isEmpty()) {
            return null;
        }

        String where = modId + " / " + internal + "#" + handler.name;

        String targetInternal;
        try {
            targetInternal = targetInternalName(mixin);
        } catch (Throwable t) {
            Trace.info("mixin-local-capture: " + where + " (" + t.getMessage() + "); left untouched");
            return null;
        }

        GameClassSources.Source game = GameClassSources.resolve();

        if (game == null) {
            Trace.info("mixin-local-capture: " + where + " - the game's class files could not be located;"
                    + " left untouched");
            return null;
        }

        ClassNode target;
        try {
            target = GameClassNodes.read(game, targetInternal.replace('/', '.'));
        } catch (Throwable t) {
            target = null;
        }

        if (target == null) {
            Trace.info("mixin-local-capture: " + where + " - target " + targetInternal + " not in the game"
                    + " class files; left untouched");
            return null;
        }

        List<String> selectors = selectors(injector);
        List<MixinLayoutIndex.AtSpec> ats = new ArrayList<>();

        for (AnnotationNode at : ats(injector)) {
            ats.add(MixinLayoutIndex.atSpec(at));
        }

        NameDecision decision = decideNameCaptures(target, targetInternal, selectors, ats, captures);

        switch (decision.verdict()) {
            case "resolves":
                return null;
            case "notmodelled":
                Trace.info("mixin-local-capture: " + where + " has a name-based @Local this pass cannot"
                        + " place (" + decision.fact() + "); left untouched");
                return null;
            case "derived":
                return applyDerivedCapture(where, handler, injector, decision, configName);
            default:
                // POLICY: act only on a proof. When no derivation is provable the annotation is left
                // exactly as the mod wrote it. The previous Mixin/MixinExtras path already handled this
                // hook, so a no-op preserves its behaviour while neutralising it would destroy it - that
                // is precisely how a capability meant to save hooks killed the loot source-map mixin.
                Trace.info("mixin-local-capture: " + where + " - name-based capture LEFT UNTOUCHED ("
                        + decision.fact() + "); no derivation is provable, so the annotation is unchanged"
                        + " and the existing Mixin/MixinExtras path still serves this hook");
                return null;
        }
    }

    /** Rewrites each derived capture as {@code @Local(index = slot)}, dropping the dead name. */
    private static String applyDerivedCapture(String where, MethodNode handler, AnnotationNode injector,
            NameDecision decision, String configName) {
        for (DerivedLocal derived : decision.derived()) {
            AnnotationNode local = findLocalAnnotation(handler, derived.parameterIndex(), derived.name());

            if (local == null) {
                Trace.warn("mixin-local-capture: " + where + " - the @Local annotation for parameter "
                        + derived.parameterIndex() + " was not found; left untouched");
                return null;
            }

            removeValue(local, "name");
            putValue(local, "index", Integer.valueOf(derived.slot()));
        }

        List<String> slots = new ArrayList<>();

        for (DerivedLocal derived : decision.derived()) {
            slots.add(derived.parameterIndex() + "->" + derived.slot());
        }

        Trace.info("mixin-local-capture: " + where + " - DERIVED name-based capture " + slots
                + " (rule=name-absent-type-unique); " + decision.fact() + "; " + configName);
        return where + " derived @Local(index) " + slots + " (" + decision.fact() + ")";
    }

    /** The {@code @Local(name=...)} annotation node of one handler parameter. */
    private static AnnotationNode findLocalAnnotation(MethodNode handler, int parameterIndex, String name) {
        AnnotationNode visible = findLocalAnnotation(handler.visibleParameterAnnotations, parameterIndex, name);

        if (visible != null) {
            return visible;
        }

        return findLocalAnnotation(handler.invisibleParameterAnnotations, parameterIndex, name);
    }

    private static AnnotationNode findLocalAnnotation(List<AnnotationNode>[] lists, int parameterIndex,
            String name) {
        if (lists == null || parameterIndex >= lists.length || lists[parameterIndex] == null) {
            return null;
        }

        for (AnnotationNode annotation : lists[parameterIndex]) {
            if (annotation == null || !LOCAL.equals(annotation.desc)) {
                continue;
            }

            List<String> names = MixinLayoutIndex.stringList(
                    MixinLayoutIndex.annotationValue(annotation, "name"));

            if (names.contains(name)) {
                return annotation;
            }
        }

        return null;
    }

    // ------------------------------------------------------------------------------------------
    // Host local variables at an injection point
    // ------------------------------------------------------------------------------------------

    /**
     * The non-null locals in scope at {@code node}, in slot order, from {@code firstLocal} up — the list Mixin
     * matches a {@code CAPTURE_FAILHARD} handler against and prints as {@code Available}.
     *
     * <p>Types come from an ASM {@link Analyzer}, except where a real {@link LocalVariableNode} row of the host
     * class covers the instruction: Mixin prefers that row, and it is the more precise answer (the analyzer
     * degrades an array element load to {@code java/lang/Object}, which is exactly the type Mixin does
     * <b>not</b> print).
     *
     * @return the list, or {@code null} when the analyzer could not produce a frame at that instruction
     */
    private static List<LocalSlot> availableLocals(ClassNode owner, MethodNode method, AbstractInsnNode node,
            int firstLocal) throws Exception {
        return localsAt(owner, method, node, firstLocal, false, firstLocal);
    }

    /**
     * The locals Mixin sees at {@code node}, with the LVT's own names where it has a row.
     *
     * @param from     first slot to report (the first non-argument slot, or the first argument slot)
     * @param argsOnly true for MixinExtras {@code @Local(argsOnly = true)}, whose context is the
     *                 target method's <b>parameters</b> ({@code Locals.getInitialMethodLocals}) rather
     *                 than every local in scope
     */
    private static List<LocalSlot> localsAt(ClassNode owner, MethodNode method, AbstractInsnNode node,
            int baseArgIndex, boolean argsOnly, int firstLocal) throws Exception {
        Frame<BasicValue>[] frames = new Analyzer<BasicValue>(new PreciseInterpreter())
                .analyze(owner.name, method);
        int index = method.instructions.indexOf(node);

        if (index < 0 || index >= frames.length || frames[index] == null) {
            return null;
        }

        Frame<BasicValue> frame = frames[index];
        Map<Integer, LocalVariableNode> rows = new LinkedHashMap<>();

        if (method.localVariables != null) {
            for (LocalVariableNode local : method.localVariables) {
                int start = method.instructions.indexOf(local.start);
                int end = method.instructions.indexOf(local.end);

                if (start >= 0 && end >= 0 && start <= index && index < end && !rows.containsKey(local.index)) {
                    rows.put(local.index, local);
                }
            }
        }

        List<LocalSlot> out = new ArrayList<>();
        int last = argsOnly ? firstLocal : frame.getLocals();

        for (int slot = baseArgIndex; slot < last; slot++) {
            BasicValue value = frame.getLocal(slot);

            if (value == null) {
                continue;
            }

            LocalVariableNode row = rows.get(slot);
            String desc = row != null ? row.desc : value.getType() == null ? null : value.getType().getDescriptor();
            String name = row != null ? row.name : null;

            if (desc != null) {
                out.add(new LocalSlot(slot, name, desc));
            }
        }

        return out;
    }

    /**
     * ASM's {@link BasicInterpreter} turns every reference type into {@code java/lang/Object}, which loses the
     * array/object identity this pass needs. This keeps the declared {@link Type} wherever the bytecode states
     * one, and merges two different reference types to {@code java/lang/Object} (a conservative common
     * supertype that needs no class loading — the bootstrap runs before any game class is defined).
     */
    private static final class PreciseInterpreter extends BasicInterpreter {

        PreciseInterpreter() {
            super(Opcodes.ASM9);
        }

        @Override
        public BasicValue newValue(Type type) {
            if (type == null) {
                return BasicValue.UNINITIALIZED_VALUE;
            }

            if (type.getSort() == Type.VOID) {
                return null;
            }

            return new BasicValue(type);
        }

        @Override
        public BasicValue merge(BasicValue a, BasicValue b) {
            if (a == null || b == null) {
                return null;
            }

            if (a.equals(b)) {
                return a;
            }

            if (a.getType() == null || b.getType() == null) {
                return BasicValue.UNINITIALIZED_VALUE;
            }

            if (a.isReference() && b.isReference()) {
                return new BasicValue(Type.getObjectType("java/lang/Object"));
            }

            return BasicValue.UNINITIALIZED_VALUE;
        }
    }

    // ------------------------------------------------------------------------------------------
    // The alignment rule
    // ------------------------------------------------------------------------------------------

    /** True when {@code available} starts (positionally) with {@code expected}'s types. */
    private static boolean startsWith(List<LocalSlot> available, List<String> expected) {
        if (available.size() < expected.size()) {
            return false;
        }

        for (int i = 0; i < expected.size(); i++) {
            if (!available.get(i).desc().equals(expected.get(i))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Every order-preserving embedding of {@code expected} into {@code available} by exact descriptor.
     * Capped at 2 results: the caller only needs to distinguish "exactly one" from "more than one".
     */
    private static List<int[]> embeddings(List<LocalSlot> available, List<String> expected) {
        List<int[]> out = new ArrayList<>();
        embed(available, expected, 0, 0, new ArrayDeque<>(), out);
        return out;
    }

    private static void embed(List<LocalSlot> available, List<String> expected, int from, int at,
            ArrayDeque<Integer> current, List<int[]> out) {
        if (out.size() > 1) {
            return;
        }

        if (at == expected.size()) {
            int[] found = new int[current.size()];
            int i = 0;

            for (int index : current) {
                found[i++] = index;
            }

            out.add(found);
            return;
        }

        int remaining = expected.size() - at;

        for (int i = from; i <= available.size() - remaining; i++) {
            if (!available.get(i).desc().equals(expected.get(at))) {
                continue;
            }

            current.addLast(i);
            embed(available, expected, i + 1, at + 1, current, out);
            current.removeLast();
        }
    }

    /**
     * The proof-by-uniqueness fallback: every declared capture type names exactly one local in scope at the
     * injection point, and no two capture parameters resolve to the same slot. This is the same test
     * MixinExtras' implicit {@code @Local(type)} applies ("exactly 1 variable with the specified type"), and
     * it is what identifies the intended locals when the host both inserted <em>and</em> moved them (measured
     * on {@code ServerPlayerGameMode.destroyBlock}, where NeoForge moved {@code state} before
     * {@code blockEntity} and added a {@code BreakBlockEvent} local between them).
     *
     * @return the pins, or {@code null} when a declared type is absent or not unique
     */
    private static List<Pinned> typeUnique(List<LocalSlot> available, List<String> expected, int firstCapture) {
        List<Pinned> out = new ArrayList<>();
        Set<Integer> used = new LinkedHashSet<>();

        for (int i = 0; i < expected.size(); i++) {
            LocalSlot only = null;

            for (LocalSlot local : available) {
                if (!local.desc().equals(expected.get(i))) {
                    continue;
                }

                if (only != null) {
                    return null; // more than one local of a declared type
                }

                only = local;
            }

            if (only == null || !used.add(only.slot())) {
                return null;
            }

            out.add(new Pinned(firstCapture + i, expected.get(i), only.slot()));
        }

        return out;
    }

    /** Human-readable candidate counts for the declared capture types, for a refusal message. */
    private static String duplicates(List<LocalSlot> available, List<String> expected) {
        List<String> parts = new ArrayList<>();

        for (String type : expected) {
            int count = 0;

            for (LocalSlot local : available) {
                if (local.desc().equals(type)) {
                    count++;
                }
            }

            parts.add(shortType(type) + " x" + count);
        }

        return String.join(", ", parts);
    }

    // ------------------------------------------------------------------------------------------
    // Resolving the injection point(s)
    // ------------------------------------------------------------------------------------------

    /**
     * The instructions a single {@code @At} selects, in order. {@code null} means this pass does not
     * reconstruct that kind (the caller leaves the hook alone).
     *
     * <p>An {@code ordinal} of -1 means "every match" to Mixin, not "the first": all of them are returned and
     * the caller requires one slot mapping that fits all. HEAD/RETURN/TAIL ignore ordinal.
     */
    private static List<AbstractInsnNode> injectionNodes(MethodNode method, AnnotationNode at,
            String targetInternal) {
        if (hasPositionShift(at)) {
            return null;
        }

        return injectionNodes(method, MixinLayoutIndex.atSpec(at), targetInternal);
    }

    /**
     * The instructions one {@code @At} selects, from the index's own parsed form. {@code null} means
     * this pass does not reconstruct that kind (the caller leaves the hook alone).
     */
    private static List<AbstractInsnNode> injectionNodes(MethodNode method, MixinLayoutIndex.AtSpec spec,
            String targetInternal) {
        if (spec == null) {
            return null;
        }

        String kind = spec.kind() == null ? "INVOKE" : spec.kind();
        List<AbstractInsnNode> matched = new ArrayList<>();

        switch (kind) {
            case "HEAD" -> {
                if (method.instructions.size() > 0) {
                    matched.add(method.instructions.get(0));
                }
            }
            case "RETURN" -> {
                for (int i = 0; i < method.instructions.size(); i++) {
                    int opcode = method.instructions.get(i).getOpcode();

                    if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                        matched.add(method.instructions.get(i));
                    }
                }
            }
            case "TAIL" -> {
                for (int i = method.instructions.size() - 1; i >= 0; i--) {
                    int opcode = method.instructions.get(i).getOpcode();

                    if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                        matched.add(method.instructions.get(i));
                        break;
                    }
                }
            }
            case "INVOKE", "INVOKE_ASSIGN" -> {
                if (spec.target() == null) {
                    return null;
                }

                matchCalls(method, spec.target(), targetInternal, matched);

                if ("INVOKE_ASSIGN".equals(kind)) {
                    List<AbstractInsnNode> afterStore = new ArrayList<>(matched.size());

                    for (AbstractInsnNode call : matched) {
                        afterStore.add(afterAssignment(method, call));
                    }

                    matched = afterStore;
                }
            }
            case "FIELD" -> {
                if (spec.target() == null) {
                    return null;
                }

                matchFields(method, spec.target(), targetInternal, matched);
            }
            default -> {
                return null;
            }
        }

        if (spec.ordinal() < 0) {
            return matched;
        }

        return spec.ordinal() < matched.size() ? List.of(matched.get(spec.ordinal())) : List.of();
    }

    private static void matchCalls(MethodNode method, String target, String targetInternal,
            List<AbstractInsnNode> out) {
        Target parsed = parseTarget(target);

        if (parsed == null) {
            return;
        }

        for (int i = 0; i < method.instructions.size(); i++) {
            if (method.instructions.get(i) instanceof MethodInsnNode call
                    && call.name.equals(parsed.name()) && call.desc.equals(parsed.desc())
                    && call.owner.equals(parsed.owner())) {
                out.add(call);
            }
        }

        if (!out.isEmpty()) {
            return;
        }

        // The annotation may name a type that inherits the member: Level.getEntities is declared on
        // EntityGetter, so the instruction's owner is an ancestor of the annotation's owner. Walk the
        // annotation owner's hierarchy and accept the first level that has matches.
        for (String owner : ancestors(parsed.owner())) {
            List<AbstractInsnNode> hits = new ArrayList<>();

            for (int i = 0; i < method.instructions.size(); i++) {
                if (method.instructions.get(i) instanceof MethodInsnNode call
                        && call.owner.equals(owner) && call.name.equals(parsed.name())
                        && call.desc.equals(parsed.desc())) {
                    hits.add(call);
                }
            }

            if (!hits.isEmpty()) {
                out.addAll(hits);
                return;
            }
        }
    }

    /**
     * The instruction Mixin's {@code AfterInvoke} (the {@code INVOKE_ASSIGN} injection point) returns
     * for one matched invocation: it inspects the instruction immediately after the call for a store,
     * then returns the first <b>real</b> instruction after that store.
     *
     * <p>Placing the anchor at the invocation instead would report the locals from <em>before</em> the
     * store, so a local the call itself assigns would look out of scope — which is a false negative,
     * not a host change. Reproducing Mixin's own rule makes "the name is not in scope" mean what it
     * says.
     */
    private static AbstractInsnNode afterAssignment(MethodNode method, AbstractInsnNode call) {
        AbstractInsnNode anchor = call;
        AbstractInsnNode next = nextReal(method.instructions, call);

        if (next instanceof VarInsnNode store && store.getOpcode() >= Opcodes.ISTORE) {
            anchor = store;
        }

        AbstractInsnNode after = nextReal(method.instructions, anchor);
        return after == null ? anchor : after;
    }

    /** The first instruction after {@code from} that has an opcode (labels, lines and frames do not). */
    private static AbstractInsnNode nextReal(InsnList insns, AbstractInsnNode from) {
        for (AbstractInsnNode node = from.getNext(); node != null; node = node.getNext()) {
            if (node.getOpcode() >= 0) {
                return node;
            }
        }

        return null;
    }

    private static void matchFields(MethodNode method, String target, String targetInternal,
            List<AbstractInsnNode> out) {
        Target parsed = parseTarget(target);

        if (parsed == null) {
            return;
        }

        for (int i = 0; i < method.instructions.size(); i++) {
            if (method.instructions.get(i) instanceof FieldInsnNode field
                    && field.owner.equals(parsed.owner()) && field.name.equals(parsed.name())
                    && field.desc.equals(parsed.desc())) {
                out.add(field);
            }
        }

        if (!out.isEmpty()) {
            return;
        }

        for (String owner : ancestors(parsed.owner())) {
            List<AbstractInsnNode> hits = new ArrayList<>();

            for (int i = 0; i < method.instructions.size(); i++) {
                if (method.instructions.get(i) instanceof FieldInsnNode field
                        && field.owner.equals(owner) && field.name.equals(parsed.name())
                        && field.desc.equals(parsed.desc())) {
                    hits.add(field);
                }
            }

            if (!hits.isEmpty()) {
                out.addAll(hits);
                return;
            }
        }
    }

    /** The annotation owner's superclasses and interfaces, nearer first, capped. */
    private static List<String> ancestors(String internal) {
        List<String> out = new ArrayList<>();
        GameClassSources.Source game = GameClassSources.resolve();

        if (game == null) {
            return out;
        }

        Set<String> visited = new LinkedHashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(internal);

        while (!pending.isEmpty() && visited.size() < 32) {
            String current = pending.poll();

            if (current == null || current.equals(internal) || !visited.add(current)) {
                continue;
            }

            out.add(current);

            try {
                ClassNode node = GameClassNodes.read(game, current.replace('/', '.'));

                if (node == null) {
                    continue;
                }

                if (node.superName != null) {
                    pending.add(node.superName);
                }

                if (node.interfaces != null) {
                    pending.addAll(node.interfaces);
                }
            } catch (Throwable t) {
                // An unreadable ancestor just ends this branch: no match is claimed from it.
            }
        }

        return out;
    }

    private record Target(String owner, String name, String desc) {}

    /** {@code Lowner;name(desc)} or {@code Lowner;name:desc}, the two Mixin @At target spellings. */
    private static Target parseTarget(String target) {
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return null;
        }

        int semi = target.indexOf(';');
        int open = target.indexOf('(', semi + 1);

        if (open >= 0) {
            return new Target(target.substring(1, semi), target.substring(semi + 1, open),
                    target.substring(open));
        }

        int colon = target.indexOf(':', semi + 1);

        if (colon < 0) {
            return null;
        }

        return new Target(target.substring(1, semi), target.substring(semi + 1, colon),
                target.substring(colon + 1));
    }

    // ------------------------------------------------------------------------------------------
    // Reading the mixin / handler
    // ------------------------------------------------------------------------------------------

    /**
     * Every {@code @Inject} on the method. The selector/handler-shape decision applies to all of them; the
     * local-capture re-resolution applies only to the ones that request a capture (see {@link #captureMode}).
     */
    private static List<AnnotationNode> findInjects(MethodNode method) {
        List<AnnotationNode> out = new ArrayList<>();

        for (List<AnnotationNode> list : List.of(method.visibleAnnotations == null ? List.<AnnotationNode>of()
                : method.visibleAnnotations, method.invisibleAnnotations == null ? List.<AnnotationNode>of()
                : method.invisibleAnnotations)) {
            for (AnnotationNode annotation : list) {
                if (annotation.desc.equals(INJECT) && annotation.values != null) {
                    out.add(annotation);
                }
            }
        }

        return out;
    }

    /** Every injector annotation on the method, of any kind (MixinExtras kinds included). */
    private static List<AnnotationNode> findInjectors(MethodNode method) {
        List<AnnotationNode> out = new ArrayList<>();

        for (List<AnnotationNode> list : List.of(method.visibleAnnotations == null ? List.<AnnotationNode>of()
                : method.visibleAnnotations, method.invisibleAnnotations == null ? List.<AnnotationNode>of()
                : method.invisibleAnnotations)) {
            for (AnnotationNode annotation : list) {
                String kind = MixinLayoutIndex.injectorKind(annotation.desc);

                if (kind != null && !"Overwrite".equals(kind)) {
                    out.add(annotation);
                }
            }
        }

        return out;
    }

    /** True when any handler parameter carries a MixinExtras sugar annotation. */
    private static boolean hasSugarParameter(MethodNode handler) {
        return sugarParameter(handler.visibleParameterAnnotations)
                || sugarParameter(handler.invisibleParameterAnnotations);
    }

    private static boolean sugarParameter(List<AnnotationNode>[] lists) {
        if (lists == null) {
            return false;
        }

        for (List<AnnotationNode> list : lists) {
            if (list == null) {
                continue;
            }

            for (AnnotationNode annotation : list) {
                if (annotation != null && annotation.desc.startsWith("Lcom/llamalad7/mixinextras/sugar/")) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * The {@code @Inject.locals} value when it is a {@code CAPTURE_*} mode (the injector asks Mixin to pass
     * the target's locals), else {@code null}. {@code NO_CAPTURE}/{@code PRINT} mean the handler carries no
     * captures, so only the selector/handler-shape half of this pass applies.
     */
    private static String captureMode(AnnotationNode inject) {
        for (int i = 0; i < inject.values.size() - 1; i += 2) {
            if (!"locals".equals(inject.values.get(i))) {
                continue;
            }

            String name = enumName(inject.values.get(i + 1));

            if (name != null && name.startsWith("CAPTURE")) {
                return name;
            }
        }

        return null;
    }

    private static String enumName(Object value) {
        // ASM encodes an enum value as String[]{descriptor, name}.
        if (value instanceof String[] pair) {
            return pair.length >= 2 ? pair[1] : null;
        }

        return null;
    }

    private static List<String> selectors(AnnotationNode inject) {
        List<String> out = new ArrayList<>();
        Object value = MixinLayoutIndex.annotationValue(inject, "method");

        for (String selector : MixinLayoutIndex.stringList(value)) {
            if (selector != null && !selector.isEmpty()) {
                out.add(selector);
            }
        }

        return out;
    }

    private static List<AnnotationNode> ats(AnnotationNode inject) {
        return MixinLayoutIndex.annotationList(MixinLayoutIndex.annotationValue(inject, "at"));
    }

    private static String atSpecValue(AnnotationNode at) {
        MixinLayoutIndex.AtSpec spec = MixinLayoutIndex.atSpec(at);
        return spec == null ? "<unreadable>" : spec.kind() + (spec.target() == null ? "" : " " + spec.target());
    }

    private static String atSummary(List<AnnotationNode> ats) {
        StringBuilder sb = new StringBuilder();

        for (AnnotationNode at : ats) {
            if (sb.length() > 0) {
                sb.append(',');
            }

            MixinLayoutIndex.AtSpec spec = MixinLayoutIndex.atSpec(at);

            if (spec == null) {
                sb.append("<unreadable>");
            } else {
                sb.append(spec.kind());

                if (spec.target() != null) {
                    sb.append(' ').append(spec.target());
                }

                if (spec.ordinal() >= 0) {
                    sb.append(" ordinal=").append(spec.ordinal());
                }
            }
        }

        return sb.toString();
    }

    /** The single class named by the mixin's {@code @Mixin} annotation, as an internal name. */
    private static String targetInternalName(ClassNode node) {
        String[] found = new String[1];
        List<?>[] lists = new List<?>[] {node.visibleAnnotations, node.invisibleAnnotations};
        int count = 0;

        for (List<?> list : lists) {
            if (list == null) {
                continue;
            }

            for (Object element : list) {
                if (!(element instanceof AnnotationNode a)
                        || !a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || a.values == null) {
                    continue;
                }

                for (int i = 0; i < a.values.size() - 1; i += 2) {
                    if (!"value".equals(a.values.get(i))) {
                        continue;
                    }

                    if (a.values.get(i + 1) instanceof List<?> targets && !targets.isEmpty()
                            && targets.get(0) instanceof Type type) {
                        count += targets.size();
                        found[0] = type.getInternalName();
                    }
                }
            }
        }

        if (found[0] == null || count != 1) {
            throw new IllegalStateException("the mixin class names " + (count == 0 ? "no" : count + "")
                    + " @Mixin target(s); capture resolution needs exactly one");
        }

        return found[0];
    }

    /**
     * How a target selector resolves. {@code method == null && refusal == null} means this pass has no
     * opinion and leaves the annotation alone; {@code refusal != null} means no Mixin callback descriptor can
     * ever match the handler and the hook must be neutralised; {@code pin != null} means the handler names a
     * different overload than Mixin's name-only rule picks, and the selector must be required to it.
     */
    private record Resolution(MethodNode method, String pin, String refusal) {
        static Resolution none() {
            return new Resolution(null, null, null);
        }

        static Resolution of(MethodNode method) {
            return new Resolution(method, null, null);
        }

        static Resolution pinTo(MethodNode method, String selector) {
            return new Resolution(method, selector, null);
        }

        static Resolution refuse(String reason) {
            return new Resolution(null, null, reason);
        }
    }

    /**
     * Resolves the method Mixin will inject into and checks that the handler can be injected into it.
     *
     * <h2>Which method a name-only selector names</h2>
     * A {@code @Inject(method = "name")} selector carries no descriptor. Mixin parses it as a
     * {@code MemberInfo} and {@code configure(Configure.SELECT_MEMBER)} promotes the default quantifier to
     * {@code SINGLE} (min 0, max 1), so {@code TargetSelectors.findRootTargets} adds <b>only the first
     * same-name method in the target class's declaration order</b> and stops. That is the method Mixin will
     * analyse and inject into; it is not necessarily the one the mod's handler describes, because a
     * dependency patch can add an overload.
     *
     * <h2>Why the return type is part of the answer</h2>
     * Mixin builds the expected callback descriptor with
     * {@code CallbackInfo.getCallInfoClassName(target.returnType)}: {@code CallbackInfo} for a {@code void}
     * target, {@code CallbackInfoReturnable} otherwise. A handler that declares the other one cannot be
     * accepted for that method under any descriptor (the "simple" descriptor uses the same class), so:
     *
     * <ol>
     *   <li>when the picked overload accepts the handler (its return type agrees with the handler's callback
     *       kind and its argument list is the handler's), it is the target;</li>
     *   <li>when it does not, the selector is <b>required</b> to the unique same-name overload that accepts
     *       the handler — the handler's own shape identifies it, exactly as the pinning rule for a described
     *       selector does;</li>
     *   <li>when no same-name overload has a return type that can carry the handler's callback kind, the hook
     *       can never apply and is neutralised loudly instead of being left to die at apply time.</li>
     * </ol>
     *
     * <p>Only the handler's annotation shape and the host class's bytecode are consulted: no mod, config,
     * class or method name.
     */
    private static Resolution resolveTarget(ClassNode target, String selector, List<String> params, int ciIndex) {
        boolean described = selector.indexOf('(') >= 0;
        String name = described ? selector.substring(0, selector.indexOf('(')) : selector;
        String desc = described ? selector.substring(selector.indexOf('(')) : null;
        List<MethodNode> sameName = new ArrayList<>();

        for (MethodNode method : target.methods) {
            if (method.name.equals(name) && (desc == null || method.desc.equals(desc))) {
                sameName.add(method);
            }
        }

        if (sameName.isEmpty()) {
            return Resolution.none();
        }

        if (desc != null) {
            return sameName.size() == 1 ? Resolution.of(sameName.get(0)) : Resolution.none();
        }

        MethodNode pick = sameName.get(0);

        if (accepts(pick, params, ciIndex)) {
            return Resolution.of(pick);
        }

        List<MethodNode> fitting = new ArrayList<>();

        for (MethodNode method : sameName) {
            if (accepts(method, params, ciIndex)) {
                fitting.add(method);
            }
        }

        if (fitting.size() == 1) {
            MethodNode only = fitting.get(0);
            return Resolution.pinTo(only, name + only.desc);
        }

        if (fitting.size() > 1) {
            // No two methods of one class share an argument list, so this is only reachable for the
            // simple-callback shape. Nothing is invented: the annotation is left as the mod wrote it.
            return Resolution.none();
        }

        boolean anyKind = false;

        for (MethodNode method : sameName) {
            if (callbackKindFits(method, params, ciIndex)) {
                anyKind = true;
                break;
            }
        }

        if (!anyKind) {
            return Resolution.refuse("the handler declares " + callbackKindName(params, ciIndex) + ", but every '"
                    + name + "' overload on the host (" + describeOverloads(sameName) + ") returns a type that"
                    + " cannot carry it, and a name-only selector resolves to the first same-name method in"
                    + " declaration order, " + describeOverload(pick) + "; no Mixin callback descriptor can"
                    + " match this handler");
        }

        // The picked overload can carry the callback kind; its argument list simply is not the handler's.
        // That is a selector/handler-shape question for the other passes.
        return Resolution.none();
    }

    /** Whether {@code method} can carry the handler: callback kind agrees, and the handler's shape fits. */
    private static boolean accepts(MethodNode method, List<String> params, int ciIndex) {
        return callbackKindFits(method, params, ciIndex)
                && (argumentsFit(params, ciIndex, paramTypes(method.desc)) || simpleCallback(params, ciIndex));
    }

    /** Mixin's callback type is decided by the target's return type; the handler must declare that one. */
    private static boolean callbackKindFits(MethodNode method, List<String> params, int ciIndex) {
        boolean returnsValue = Type.getReturnType(method.desc) != Type.VOID_TYPE;
        boolean returnable = params.get(ciIndex).equals(CIR);
        return returnsValue == returnable;
    }

    /** A handler that declares only the callback parameter uses Mixin's "simple" callback descriptor. */
    private static boolean simpleCallback(List<String> params, int ciIndex) {
        return ciIndex == 0 && params.size() == 1;
    }

    private static String callbackKindName(List<String> params, int ciIndex) {
        return params.get(ciIndex).equals(CIR) ? "CallbackInfoReturnable" : "CallbackInfo";
    }

    private static String describeOverloads(List<MethodNode> methods) {
        List<String> parts = new ArrayList<>();

        for (MethodNode method : methods) {
            parts.add(describeOverload(method));
        }

        return String.join(", ", parts);
    }

    private static String describeOverload(MethodNode method) {
        return method.name + method.desc;
    }

    /**
     * Whether the handler's non-capture parameters are the target's argument list, in the one of Mixin's
     * three shapes this pass accepts. Anything else is a handler-shape question for another pass.
     */
    private static boolean argumentsFit(List<String> params, int ciIndex, List<String> targetArgs) {
        if (ciIndex == 0) {
            if (params.size() < 1 + targetArgs.size()) {
                return false;
            }

            return params.subList(1, 1 + targetArgs.size()).equals(targetArgs);
        }

        if (params.size() < targetArgs.size()) {
            return false;
        }

        return params.subList(0, targetArgs.size()).equals(targetArgs);
    }

    private static int indexOfCi(List<String> params) {
        for (int i = 0; i < params.size(); i++) {
            if (params.get(i).equals(CI) || params.get(i).equals(CIR)) {
                return i;
            }
        }

        return -1;
    }

    private static List<String> paramTypes(String descriptor) {
        List<String> out = new ArrayList<>();

        for (Type arg : Type.getArgumentTypes(descriptor)) {
            out.add(arg.getDescriptor());
        }

        return out;
    }

    private static boolean hasValue(AnnotationNode annotation, String key) {
        if (annotation == null || annotation.values == null) {
            return false;
        }

        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (key.equals(annotation.values.get(i))) {
                return true;
            }
        }

        return false;
    }

    /**
     * True when the @At changes its position with {@code shift}/{@code by}. An explicit
     * {@code shift = Shift.NONE} (the default, written out) is not a change.
     */
    private static boolean hasPositionShift(AnnotationNode at) {
        if (at.values == null) {
            return false;
        }

        for (int i = 0; i < at.values.size() - 1; i += 2) {
            String key = String.valueOf(at.values.get(i));

            if (!"shift".equals(key) && !"by".equals(key)) {
                continue;
            }

            Object value = at.values.get(i + 1);

            if ("shift".equals(key) && value instanceof String[] pair && pair.length >= 2
                    && "NONE".equals(pair[1])) {
                continue;
            }

            if ("by".equals(key) && value instanceof Integer amount && amount == 0) {
                continue;
            }

            return true;
        }

        return false;
    }

    /**
     * Requires the name-only selector to name one exact method. The value is the annotation's array form
     * ({@code method = ["name(desc)"]}), which is what Mixin's {@code @Inject.method} is declared as.
     */
    private static void pinSelector(AnnotationNode annotation, String selector) {
        List<Object> replacement = new ArrayList<>();
        replacement.add(selector);
        putValue(annotation, "method", replacement);
    }

    /** Replaces {@code key}'s value in place, or appends the pair when it is absent. */
    private static void putValue(AnnotationNode annotation, String key, Object value) {
        if (annotation.values == null) {
            annotation.values = new ArrayList<>();
        }

        for (int i = 0; i < annotation.values.size() - 1; i += 2) {
            if (key.equals(annotation.values.get(i))) {
                annotation.values.set(i + 1, value);
                return;
            }
        }

        annotation.values.add(key);
        annotation.values.add(value);
    }

    private static void removeValue(AnnotationNode annotation, String key) {
        if (annotation.values == null) {
            return;
        }

        for (int i = annotation.values.size() - 2; i >= 0; i -= 2) {
            if (key.equals(annotation.values.get(i))) {
                annotation.values.remove(i);
                annotation.values.remove(i);
            }
        }
    }

    /** Adds {@code @Local(index = slot)} to one handler parameter (CLASS retention → invisible). */
    @SuppressWarnings("unchecked")
    private static void addLocalByIndex(MethodNode method, int parameterIndex, String type, int slot) {
        int paramCount = Type.getArgumentTypes(method.desc).length;

        if (method.invisibleParameterAnnotations == null
                || method.invisibleParameterAnnotations.length < paramCount) {
            List<AnnotationNode>[] fresh = (List<AnnotationNode>[]) new List<?>[paramCount];

            if (method.invisibleParameterAnnotations != null) {
                System.arraycopy(method.invisibleParameterAnnotations, 0, fresh, 0,
                        method.invisibleParameterAnnotations.length);
            }

            method.invisibleParameterAnnotations = fresh;
        }

        List<AnnotationNode> list = method.invisibleParameterAnnotations[parameterIndex];

        if (list == null) {
            list = new ArrayList<>();
            method.invisibleParameterAnnotations[parameterIndex] = list;
        }

        for (AnnotationNode existing : list) {
            if (existing.desc.equals(LOCAL)) {
                return; // already pinned (e.g. by a previous pass)
            }
        }

        AnnotationNode local = new AnnotationNode(LOCAL);
        local.values = new ArrayList<>();
        local.values.add("type");
        local.values.add(Type.getType(type));
        local.values.add("index");
        local.values.add(slot);
        list.add(local);
    }

    // ------------------------------------------------------------------------------------------
    // Reporting helpers
    // ------------------------------------------------------------------------------------------

    private static boolean sameSlots(List<Pinned> a, List<Pinned> b) {
        if (a.size() != b.size()) {
            return false;
        }

        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).slot() != b.get(i).slot() || !a.get(i).type().equals(b.get(i).type())) {
                return false;
            }
        }

        return true;
    }

    private static List<Integer> slotsOf(List<Pinned> pins) {
        List<Integer> out = new ArrayList<>();

        for (Pinned pin : pins) {
            out.add(pin.slot());
        }

        return out;
    }

    private static String describe(List<LocalSlot> locals) {
        List<String> parts = new ArrayList<>();

        for (LocalSlot local : locals) {
            parts.add(local.slot() + ":" + shortType(local.desc()));
        }

        return parts.toString();
    }

    private static String shortType(String descriptor) {
        Type type = Type.getType(descriptor);

        if (type.getSort() == Type.ARRAY) {
            return shortType(type.getElementType().getDescriptor()) + "[]".repeat(type.getDimensions());
        }

        if (type.getSort() == Type.OBJECT) {
            return type.getInternalName().substring(type.getInternalName().lastIndexOf('/') + 1);
        }

        return descriptor;
    }
}
