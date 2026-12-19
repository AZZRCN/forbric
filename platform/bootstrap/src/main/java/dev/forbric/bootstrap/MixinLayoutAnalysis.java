package dev.forbric.bootstrap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * A deliberately narrow re-implementation of the part of Mixin's injection-point matching that can
 * decide, with certainty, that an injector will <b>not</b> inject.
 *
 * <h2>The contract: certainty about failure, silence otherwise</h2>
 * This is not a Mixin emulator and must never be used as one. It only ever answers
 * "will this injector match <b>zero</b> instructions, given the class Mixin is about to receive?"
 * and it answers {@link Result#UNSUPPORTED} for anything it cannot decide. Every rule below is
 * conservative in the same direction:
 *
 * <ul>
 *   <li>Only {@code @At} kinds with an explicit {@code target} are resolved (INVOKE / INVOKE_ASSIGN /
 *       INVOKE_STRING / FIELD / NEW). {@code HEAD} / {@code TAIL} / {@code RETURN} have no target
 *       and are reported UNSUPPORTED -- which is correct, not a gap: those cannot be displaced by
 *       a NeoForge patch, because {@code HEAD} is the first instruction and {@code TAIL} is the
 *       last {@code RETURN} whatever the body looks like. They are exactly the injector shapes that
 *       are robust here.</li>
 *   <li>A selector without a descriptor matches every overload, and Mixin sums callbacks over all of
 *       them, so zero is only concluded when <b>every</b> resolved overload yields zero.</li>
 *   <li>An injector is only declared failing when <b>all</b> of its {@code @At}s resolve, and the
 *       total match count over every {@code (@At}, target method) pair is zero. One unsupported
 *       {@code @At} makes the whole injector UNSUPPORTED, because the total can no longer be bounded.</li>
 * </ul>
 *
 * <h2>Slice semantics, taken from Mixin's own source</h2>
 * {@code MethodSlice.getSlice} (fabric-mixin, MethodSlice.java:371-389) computes
 * {@code start = find(from, default 0, fail 0)} and {@code end = find(to, default max, fail start)},
 * with {@code Specifier.FIRST}; {@code start > end} throws {@code InvalidSliceException}. A
 * {@code from} anchor that no longer matches therefore does <b>not</b> fail the injector -- it
 * silently widens the window to the whole method, which is the worst outcome of all and one this
 * class reports separately.
 */
final class MixinLayoutAnalysis {

    enum Result {
        /** Every At matched at least once somewhere. */
        MATCHES,
        /** The injection point cannot match in this class: Mixin will inject 0 callbacks. */
        NO_TARGET,
        /** {@code slice.from} matched in no window and the target still exists: Mixin silently widens. */
        SILENT_SLICE_DRIFT,
        /** {@code slice.from} is after {@code slice.to}: Mixin throws InvalidSliceException. */
        NEGATIVE_SLICE,
        /**
         * A bare-name selector resolved to several members and <b>Mixin picked one with no caller</b>
         * while exactly one other member of that name <b>is</b> called. The pick is provably wrong --
         * that part needs no @At -- so the injector either fires on a method the game never calls, or
         * misses that method entirely and throws.
         *
         * <p>Whether it throws is decided separately, by {@link #matches()}: a non-zero match count
         * means the callback count is satisfied and Mixin stays silent (the strictly worse case, and
         * the one {@code JE26.2-lifecycle-interface-map.md} 7.1.14 records for sodium), while a zero
         * match count means Mixin's own required-callback check fails.
         */
        DEAD_OVERLOAD_SELECTED,
        /**
         * A bare-name selector resolved to several members and <b>no single one can be proven to be
         * the live one</b> -- several have callers, or none does. Nothing may be rewritten here; the
         * honest output is the refusal plus the evidence.
         */
        OVERLOAD_NOT_DECIDABLE,
        /**
         * The injector declares no {@code @At} at all, so its injection point was never evaluated.
         * A MixinExtras {@code constant = @Constant(...)} selector is the measured cause. Never
         * clean, never a claim of loss.
         */
        NO_AT_UNRESOLVED,
        /**
         * The handler's declared parameter list cannot be the list Mixin builds from this target:
         * Mixin's {@code Injector.validateParams} compares the two positionally and throws
         * {@code InvalidInjectionException} on the first unequal type (there is no implicit
         * conversion; only an explicit {@code @Coerce} widening is accepted). Measured 2026-12-05 on
         * an {@code @ModifyReturnValue} handler whose first non-return parameter is {@code Block}
         * while the host method's first argument became {@code BlockState}. This is a decided death,
         * not an unresolved anchor: the types are in the annotation and the host descriptor.
         */
        HANDLER_MISMATCH,
        /** Not decidable by this class; the injector is left alone. */
        UNSUPPORTED
    }

    /**
     * @param overloadPick whether the match count was taken against the single member Mixin's
     *                     {@code Quantifier.DEFAULT} picks for a bare-name selector. When true and
     *                     {@link #result()} is {@code NO_TARGET}, the instruction exists in the class
     *                     but not in the member Mixin actually targets, which is the documented cause
     *                     of a required-injector {@code InjectionError} -- the caller must report that
     *                     reason instead of the generic "member moved" one.
     */
    record Detail(Result result, String explanation, int matches, String atDescription, boolean overloadPick) {
        static Detail unsupported() {
            return new Detail(Result.UNSUPPORTED, "", 0, "", false);
        }
    }

    /**
     * Whether the <b>dead</b> member Mixin picked demonstrably satisfies every {@code @At} of this
     * injector, so that Mixin's required-callback count is met and it stays silent.
     *
     * <p>This is the one decision the overload rule cannot make by itself, and the caller must not
     * guess it, because the two outcomes are opposite:
     *
     * <ul>
     *   <li><b>Proven silent</b>: every {@code @At} resolves inside the dead member. Then the
     *       callback count is satisfied, Mixin reports nothing, and the hook is dead -- the strictly
     *       worse case {@code JE26.2-lifecycle-interface-map.md} 7.1.14 records. Reporting it as fatal
     *       would manufacture a failure Mixin does not produce, so it is a WARN.</li>
     *   <li><b>Not proven silent</b>: some {@code @At} cannot resolve inside the dead member, or this
     *       layer cannot resolve that {@code @At} shape at all ({@code HEAD}/{@code TAIL}/{@code RETURN}
     *       have no target). Then the injector's own count may fail exactly as in
     *       {@link Result#NO_TARGET}, so Mixin's own fatality rule applies unchanged. Note the
     *       asymmetry: <b>unresolvable is treated as "may throw"</b>, which can only make the
     *       preflight more cautious, never less.</li>
     * </ul>
     *
     * <p>The second branch means an {@code @At} shape this layer declines to resolve is never allowed
     * to launder a dead hook into "clean": it becomes a reported finding either way.
     */
    static boolean deadMemberSatisfiesAllAts(MethodNode dead, MixinLayoutIndex.Candidate candidate) {
        List<MixinLayoutIndex.AtSpec> ats = candidate.ats();
        if (dead == null || ats.isEmpty()) {
            return false;
        }
        MixinLayoutIndex.SliceSpec unnamed = null;
        for (MixinLayoutIndex.SliceSpec s : candidate.slices()) {
            if (s.id() == null || s.id().isEmpty()) {
                unnamed = s;
            }
        }
        List<AbstractInsnNode> insns = instructions(dead);
        int max = insns.size() - 1;
        for (MixinLayoutIndex.AtSpec at : ats) {
            // HEAD / RETURN / TAIL have no target and cannot be displaced by a patch: HEAD is the
            // first instruction, RETURN is a RETURN, TAIL is the last RETURN, in any body. A
            // non-empty member therefore satisfies all three, and "satisfied by the dead member" is
            // the safe conclusion here -- it is what keeps sodium's `@At("HEAD")`
            // (LevelExtractor.extractVisibleBlockEntities) a WARN instead of a manufactured fatal.
            if (isAlwaysSatisfiedAt(at.kind())) {
                if (insns.isEmpty()) {
                    return false;
                }
                continue;
            }
            if (!supported(at)) {
                return false;
            }
            MixinLayoutIndex.SliceSpec slice = unnamed;
            if (at.sliceId() != null && !at.sliceId().isEmpty()) {
                slice = null;
                for (MixinLayoutIndex.SliceSpec s : candidate.slices()) {
                    if (at.sliceId().equals(s.id())) {
                        slice = s;
                    }
                }
            }
            int start = 0;
            int end = max;
            if (slice != null) {
                if (slice.from() != null) {
                    if (!supported(slice.from())) {
                        return false;
                    }
                    List<Integer> fm = rawMatches(insns, slice.from());
                    start = fm.isEmpty() ? 0 : fm.get(0);
                }
                if (slice.to() != null) {
                    if (!supported(slice.to())) {
                        return false;
                    }
                    List<Integer> tm = rawMatches(insns, slice.to());
                    end = tm.isEmpty() ? start : tm.get(0);
                }
            }
            if (start > end) {
                return false;
            }
            int need = at.ordinal() >= 0 ? at.ordinal() + 1 : 1;
            int hits = 0;
            for (Integer i : rawMatches(insns, at)) {
                if (i >= start && i <= end) {
                    hits++;
                }
            }
            if (hits < need) {
                return false;
            }
        }
        return true;
    }

    /**
     * The bare-name choices that need a repair, for a candidate whose {@code analyse} already
     * concluded {@link Result#DEAD_OVERLOAD_SELECTED}. Kept next to the rule so the decision and the
     * member it acted on come from one place.
     */
    static List<OverloadChoice> repairs(ClassNode target, MixinLayoutIndex.Candidate candidate) {
        List<OverloadChoice> out = new ArrayList<>();
        for (String selector : candidate.selectors()) {
            OverloadChoice choice = overloadChoice(target, selector);
            if (choice == null || !choice.decidable()) {
                continue;
            }
            if (!choice.mixinPicks().desc.equals(choice.live().get(0).desc)) {
                out.add(choice);
            }
        }
        return out;
    }

    /**
     * The outcome of applying the bare-name-overload rule to one selector.
     *
     * @param overloads      every member of the name, in classfile order
     * @param mixinPicks     the member Mixin's {@code Quantifier.DEFAULT} selects, i.e. index 0
     * @param live           the members with at least one intra-class caller
     * @param repairSelector the selector, rewritten to pin the live member's descriptor; non-null
     *                       exactly when {@link #decidable()} is true
     */
    record OverloadChoice(List<MethodNode> overloads, MethodNode mixinPicks, List<MethodNode> live,
            String repairSelector) {

        boolean decidable() {
            return repairSelector != null;
        }
    }

    /** A member with its liveness proof, for the report. */
    private static String describe(MethodNode m) {
        return m.name + m.desc + (deprecated(m) ? " [deprecated]" : "");
    }

    static boolean deprecated(MethodNode m) {
        if (m.invisibleAnnotations != null) {
            for (AnnotationNode a : m.invisibleAnnotations) {
                if ("Ljava/lang/Deprecated;".equals(a.desc)) {
                    return true;
                }
            }
        }
        if (m.visibleAnnotations != null) {
            for (AnnotationNode a : m.visibleAnnotations) {
                if ("Ljava/lang/Deprecated;".equals(a.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private MixinLayoutAnalysis() {}

    /** One member reference from an {@code @At(target=...)} string, in Mixin's own syntax. */
    private record Member(String owner, String name, String desc) {

        static Member parse(String target) {
            String t = target == null ? "" : target.trim();
            if (t.isEmpty()) {
                return null;
            }
            int paren = t.indexOf('(');
            if (paren >= 0) {
                String[] on = splitOwner(t.substring(0, paren));
                return new Member(on[0], on[1], t.substring(paren));
            }
            int colon = t.lastIndexOf(':');
            if (colon >= 0) {
                String[] on = splitOwner(t.substring(0, colon));
                return new Member(on[0], on[1], t.substring(colon + 1));
            }
            String[] on = splitOwner(t);
            return new Member(on[0], on[1], null);
        }

        /**
         * Mixin accepts {@code Lowner;name}, {@code owner.name} and a bare {@code name}. The first
         * separates owner and name with ';', the second with '.', so a '.' split must not be applied
         * to the first form (it would swallow the name into the owner and match nothing).
         */
        private static String[] splitOwner(String head) {
            if (head.startsWith("L") && head.indexOf(';') >= 0) {
                int semi = head.indexOf(';');
                return new String[] { head.substring(1, semi), head.substring(semi + 1) };
            }
            int dot = head.lastIndexOf('.');
            if (dot < 0) {
                return new String[] { null, head };
            }
            String owner = head.substring(0, dot);
            if (owner.indexOf('.') >= 0 && owner.indexOf('/') < 0) {
                owner = owner.replace('.', '/');
            }
            return new String[] { owner, head.substring(dot + 1) };
        }
    }

    /** Instructions of a method that carry an opcode (labels/line numbers/frames are filtered out). */
    private static List<AbstractInsnNode> instructions(MethodNode m) {
        List<AbstractInsnNode> out = new ArrayList<>();
        for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n.getOpcode() >= 0) {
                out.add(n);
            }
        }
        return out;
    }

    static List<MethodNode> selectors(ClassNode target, String selector) {
        List<MethodNode> out = new ArrayList<>();
        if (target == null || selector == null) {
            return out;
        }
        String sel = selector.trim();
        String name;
        String desc = null;
        int paren = sel.indexOf('(');
        if (paren >= 0) {
            name = sel.substring(0, paren);
            desc = sel.substring(paren);
        } else {
            name = sel;
        }
        if (name.startsWith("L") && name.endsWith(";")) {
            name = name.substring(1, name.length() - 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            name = name.substring(dot + 1);
        }
        if (name.indexOf('*') >= 0 || name.indexOf('?') >= 0) {
            return out; // wildcard selector: not decidable here
        }
        for (MethodNode m : target.methods) {
            if (m.name.equals(name) && (desc == null || m.desc.equals(desc))) {
                out.add(m);
            }
        }
        return out;
    }

    static MethodNode method(ClassNode target, String name, String desc) {
        if (target == null) {
            return null;
        }
        for (MethodNode m : target.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) {
                return m;
            }
        }
        return null;
    }

    /**
     * Every {@code name+descriptor} the target class's <b>own body</b> invokes <b>on itself</b>.
     *
     * <p>This is the whole evidential basis of the overload rule, so its limits are stated rather
     * than assumed:
     *
     * <ul>
     *   <li>It answers "is this member called from inside its own class", which for a
     *       <b>deprecated delegate</b> -- the shape NeoForge's patches produce, and the only shape
     *       the caller acts on -- is the complete question. A private delegate cannot be called
     *       from anywhere else.</li>
     *   <li>It deliberately does <b>not</b> scan the rest of Minecraft. A same-named call on a
     *       different owner says nothing about which overload of <em>this</em> class is live, and
     *       scanning 26k classes to strengthen a case that does not need strengthening would trade
     *       a proof for a search.</li>
     *   <li>{@code invokespecial <init>} is excluded: a constructor is not an injector target, and
     *       counting it would make every class's {@code <init>} overload set look "live".</li>
     *   <li>Self-recursion is counted. That is intentional: a member that only calls itself is
     *       still not reachable from the class's real entry points, so the caller must not treat
     *       {@code live} as reachability. The decision below therefore requires <b>exactly one</b>
     *       live member, and the preflight reports the choice rather than acting silently.</li>
     * </ul>
     */
    static List<String> callSignatures(ClassNode target) {
        List<String> called = new ArrayList<>();
        String self = target.name;
        for (MethodNode m : target.methods) {
            for (AbstractInsnNode n = m.instructions == null ? null : m.instructions.getFirst(); n != null; n = n.getNext()) {
                if (!(n instanceof MethodInsnNode mi)) {
                    continue;
                }
                if (mi.getOpcode() == Opcodes.INVOKESPECIAL && "<init>".equals(mi.name)) {
                    continue;
                }
                if (!self.equals(mi.owner)) {
                    continue;
                }
                String sig = mi.name + mi.desc;
                if (!called.contains(sig)) {
                    called.add(sig);
                }
            }
        }
        return called;
    }

    /**
     * The overload-disambiguation rule, stated once and used by both the diagnosis and the repair.
     *
     * <blockquote>
     * When a bare-name target resolves to several members, choose the one that is actually called,
     * provable from the target class's own bytecode. If that cannot be decided uniquely -- several
     * members have callers, or none does -- refuse.
     * </blockquote>
     *
     * <p>{@code Quantifier.DEFAULT} has {@code clampedMax == 1} ({@code Quantifier.java:104-106},
     * {@code DEFAULT = new Quantifier(0, -1)}), so {@code TargetSelector.runSelector} stops at the
     * first match and takes it as the single target. Classfile order therefore decides, and that is
     * {@code overloads.get(0)} -- never {@code get(size - 1)} and never "all of them".
     *
     * @return {@code null} when the selector pins a descriptor, is a wildcard, or matches fewer than
     *         two members: in those cases Mixin's choice is already unambiguous and nothing is owed
     */
    static OverloadChoice overloadChoice(ClassNode target, String selector) {
        String sel = selector == null ? "" : selector.trim();
        if (target == null || sel.isEmpty() || sel.indexOf('(') >= 0) {
            return null;
        }
        String name = sel;
        if (name.startsWith("L") && name.endsWith(";")) {
            name = name.substring(1, name.length() - 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            name = name.substring(dot + 1);
        }
        if (name.isEmpty() || name.indexOf('*') >= 0 || name.indexOf('?') >= 0) {
            return null;
        }
        List<MethodNode> overloads = new ArrayList<>();
        for (MethodNode m : target.methods) {
            if (m.name.equals(name)) {
                overloads.add(m);
            }
        }
        if (overloads.size() < 2) {
            return null;
        }
        List<String> called = callSignatures(target);
        List<MethodNode> live = new ArrayList<>();
        for (MethodNode m : overloads) {
            if (called.contains(m.name + m.desc)) {
                live.add(m);
            }
        }
        MethodNode picks = overloads.get(0);
        String repair = live.size() == 1 ? picks.name + live.get(0).desc : null;
        return new OverloadChoice(List.copyOf(overloads), picks, List.copyOf(live), repair);
    }

    /**
     * {@code @At} shapes that any non-empty method satisfies, so a patch cannot displace them.
     *
     * <p>These are exactly the shapes the main match arithmetic reports {@code UNSUPPORTED}, and that
     * is correct there -- it cannot say how many matches there are. Here the question is only
     * "is this satisfied by this member at all", which for these three has a provable answer.
     */
    private static boolean isAlwaysSatisfiedAt(String kind) {
        return "HEAD".equals(kind) || "TAIL".equals(kind);
    }

    private static boolean supported(MixinLayoutIndex.AtSpec at) {
        if (at == null || at.kind() == null) {
            return false;
        }
        if ("RETURN".equals(at.kind())) {
            // RETURN is supported so that its own `ordinal` is honoured. BeforeReturn matches the
            // return opcode of the target method and, when ordinal >= 0, only that zero-based
            // occurrence; Mixin reports "Scanned 0 target(s)" when the method has fewer returns than
            // ordinal+1. HEAD/TAIL carry no ordinal semantics and stay in isAlwaysSatisfiedAt.
            return true;
        }
        if (at.target() == null) {
            return false;
        }
        switch (at.kind()) {
            case "INVOKE":
            case "INVOKE_ASSIGN":
            case "INVOKE_STRING":
            case "FIELD":
            case "NEW":
                return true;
            default:
                return false;
        }
    }

    /** Any JVM return opcode; one method always uses exactly one of them. */
    private static boolean isReturnOpcode(int opcode) {
        return opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN;
    }

    /**
     * The number of injection points Mixin can actually schedule at this {@code @At}, given how many
     * times its target instruction occurs in the window.
     *
     * <p>An {@code @At} with {@code ordinal = N} (N &gt;= 0) selects the N-th match, 0-based; when the
     * window contains fewer than {@code N + 1} matches there is nothing to select, and Mixin reports
     * the injection point as unresolved ({@code Scanned 0 target(s)}) even though the instruction is
     * present. Counting raw occurrences therefore reports a match Mixin can never make. An
     * {@code ordinal = -1} means "last match" and is satisfied by any non-empty window; an absent
     * {@code ordinal} is also -1 in this model ({@link MixinLayoutIndex.AtSpec#ordinal()} defaults to
     * -1).
     *
     * <p>MEASURED 2026-12-05 on polymania: {@code polymer-core}'s
     * {@code item.packet.ItemStackPacketCodecMixin#polymer$addSyncedDefaults} is a
     * {@code @ModifyArg(method = "encode(...)")} whose {@code @At(INVOKE
     * StreamCodec.encode(Object,Object), ordinal = 1)} occurs exactly once in the selected member.
     * The raw count was 1, this class reported {@code MATCHES}, the preflight stayed silent, and
     * Mixin aborted the launch with
     * {@code Argument modifier method ... failed injection check, (0/1) succeeded. Scanned 0 target(s)}
     * before any Forbric decision named it. With this rule the count is 0 ({@code 1 <= ordinal}), the
     * hook is a decided {@code NO_TARGET}, and the disable pass neutralises it instead.
     */
    private static int scheduledCount(MixinLayoutIndex.AtSpec at, int inWindow) {
        if (inWindow <= 0) {
            return 0;
        }
        int ordinal = at == null ? -1 : at.ordinal();
        // ordinal < 0 imposes no ordinal restriction, which any non-empty window satisfies.
        return ordinal >= 0 && inWindow <= ordinal ? 0 : inWindow;
    }

    private static List<Integer> rawMatches(List<AbstractInsnNode> insns, MixinLayoutIndex.AtSpec at) {
        List<Integer> out = new ArrayList<>();
        if (at == null || at.kind() == null) {
            return out;
        }
        if ("NEW".equals(at.kind())) {
            return newMatches(insns, at.target());
        }
        if ("RETURN".equals(at.kind())) {
            // BeforeReturn.find: every return opcode of the target's return type. A method has one
            // return type, so every return instruction in its body carries the same opcode.
            for (int i = 0; i < insns.size(); i++) {
                if (isReturnOpcode(insns.get(i).getOpcode())) {
                    out.add(i);
                }
            }
            return out;
        }
        Member mem = Member.parse(at.target());
        if (mem == null) {
            return out;
        }
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode n = insns.get(i);
            boolean hit = false;
            switch (at.kind()) {
                case "INVOKE":
                case "INVOKE_ASSIGN":
                case "INVOKE_STRING":
                    if (n instanceof MethodInsnNode mi) {
                        hit = eq(mem.owner(), mi.owner) && mem.name().equals(mi.name) && eq(mem.desc(), mi.desc);
                    }
                    break;
                case "FIELD":
                    if (n instanceof FieldInsnNode fi) {
                        hit = eq(mem.owner(), fi.owner) && mem.name().equals(fi.name) && eq(mem.desc(), fi.desc);
                    }
                    break;
                default:
                    break;
            }
            if (hit) {
                out.add(i);
            }
        }
        return out;
    }

    /**
     * {@code @At("NEW")}, following Mixin's own {@code BeforeNew} (BeforeNew.java:109-192) exactly:
     * the target is a <b>constructor selector</b>, not an {@code owner.name} member. It may be a
     * bare class ({@code net.minecraft.Foo}), an {@code Lowner;} type, or a full constructor
     * descriptor ({@code (Lnet/minecraft/world/item/Item$Properties;)Lnet/minecraft/world/item/Item;})
     * in which case the matching {@code INVOKESPECIAL <init>} must also match.
     *
     * <p>Getting this wrong is not academic: parsing {@code ...game.ClientboundUpdateRecipesPacket}
     * as {@code owner=...game, name=ClientboundUpdateRecipesPacket} reports Fabric API's
     * {@code PlayerListMixin} as a guaranteed failure when it is not, and the preflight would then
     * abort a working launch. That was measured -- see the first preflight run in
     * {@code probe/evidence/MIXIN-LAYOUT-BLOCKER-2026-10-06.md}.
     */
    private static List<Integer> newMatches(List<AbstractInsnNode> insns, String rawTarget) {
        List<Integer> out = new ArrayList<>();
        if (rawTarget == null) {
            return out;
        }
        String t = rawTarget.trim().replace('.', '/');
        String desc = null;
        String head = t;
        int paren = t.indexOf('(');
        if (paren >= 0) {
            desc = t.substring(paren);
            head = t.substring(0, paren);
        }
        String ctorType = null;
        String ctorDesc = null;
        if (desc != null && desc.indexOf('(') == 0 && desc.indexOf(')') >= 0) {
            int close = desc.indexOf(')');
            // MemberInfo.toCtorDesc() == Bytecode.changeDescriptorReturnType(desc, "V"):
            // the constructor descriptor's return type is always V, never the annotated type.
            // Comparing the raw annotated descriptor against `INVOKESPECIAL <init>` fails on that
            // difference and reports a working injector as a guaranteed failure.
            ctorDesc = desc.substring(0, close + 1) + "V";
            // MemberInfo.toCtorType() prefers the RETURN type of the descriptor when there is one.
            String returnType = desc.substring(close + 1);
            ctorType = returnType.startsWith("L") && returnType.endsWith(";")
                    ? returnType.substring(1, returnType.length() - 1)
                    : returnType;
        }
        if (ctorType == null) {
            if (head.startsWith("L") && head.endsWith(";")) {
                head = head.substring(1, head.length() - 1);
            }
            ctorType = head.isEmpty() ? null : head;
        }
        if (ctorType == null || ctorType.isEmpty()) {
            return out;
        }
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode n = insns.get(i);
            if (!(n instanceof TypeInsnNode ti) || n.getOpcode() != Opcodes.NEW) {
                continue;
            }
            if (!ctorType.equals(ti.desc)) {
                continue;
            }
            if (ctorDesc != null && !hasMatchingInit(insns, i, ctorDesc)) {
                continue;
            }
            out.add(i);
        }
        return out;
    }

    /** Mixin's {@code BeforeNew.findInitNodeFor} (BeforeNew.java:172-187), over the filtered list. */
    private static boolean hasMatchingInit(List<AbstractInsnNode> insns, int newIndex, String ctorDesc) {
        int depth = 0;
        for (int j = newIndex; j < insns.size(); j++) {
            AbstractInsnNode n = insns.get(j);
            if (n instanceof MethodInsnNode mi && n.getOpcode() == Opcodes.INVOKESPECIAL && "<init>".equals(mi.name)) {
                depth--;
                if (depth == 0) {
                    return mi.owner.equals(((TypeInsnNode) insns.get(newIndex)).desc) && mi.desc.equals(ctorDesc);
                }
            } else if (n instanceof TypeInsnNode t2 && n.getOpcode() == Opcodes.NEW) {
                depth++;
            }
        }
        return false;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /**
     * The name-based local capture decision for a candidate, or {@code null} when the handler has no
     * MixinExtras {@code @Local(name = ...)} parameter.
     *
     * <p>This is the <b>same</b> rule {@link MixinLocalCaptureProbe} applies to the overlay, so the
     * decision ledger and the rewrite cannot disagree. It is a separate entry point rather than a
     * {@link Result} branch because the analysis of an unresolved capture does not describe an
     * {@code @At} match count: the injection point exists, and the handler's sugar parameter is what
     * cannot be bound.
     */
    static MixinLocalCaptureProbe.NameDecision nameCapture(ClassNode target,
            MixinLayoutIndex.Candidate candidate) {
        return MixinLocalCaptureProbe.decideNameCaptures(target, candidate);
    }

    /** The concrete result of resolving one injector against the class Mixin is about to receive. */
    static Detail analyse(ClassNode target, MixinLayoutIndex.Candidate candidate) {
        if (target == null) {
            return Detail.unsupported();
        }
        if (candidate.constant() != null) {
            // @ModifyConstant has no @At: its injection point is the constant value, so none of the
            // @At arithmetic below (including the bare-name-overload rule) applies to it.
            return analyseConstant(target, candidate);
        }

        // ---- step 0: the bare-name-overload rule, evaluated FIRST and independently of the @At --
        // The decision is a property of the SELECTOR and the class's own bytecode, so it does not
        // depend on whether this layer can also resolve the injector's @At. Evaluating it only when
        // the @At happens to be resolvable would hide exactly the cases it exists for: sodium's
        // LevelExtractor hook is `@At("HEAD")`, which this layer marks UNSUPPORTED (HEAD cannot be
        // displaced), and that is the measured silent-death case in
        // JE26.2-lifecycle-interface-map.md 7.1.14.
        List<String> repairs = new ArrayList<>();
        for (String selector : candidate.selectors()) {
            OverloadChoice choice = overloadChoice(target, selector);
            if (choice == null || !choice.decidable()) {
                continue;
            }
            if (choice.mixinPicks().desc.equals(choice.live().get(0).desc)) {
                continue; // Mixin already picks the live member: nothing is owed
            }
            repairs.add("selector \"" + selector + "\" selects " + describe(choice.mixinPicks())
                    + " (no caller in " + target.name.replace('/', '.') + "); the called member is "
                    + describe(choice.live().get(0))
                    + "; the mechanical repair is method = \"" + choice.repairSelector() + "\"");
        }
        if (!repairs.isEmpty()) {
            return new Detail(Result.DEAD_OVERLOAD_SELECTED,
                    "the bare-name selector resolves to several members of that name and Mixin's"
                            + " Quantifier.DEFAULT (clampedMax == 1) takes the FIRST in classfile order,"
                            + " which has no caller in the class's own bytecode -- so this injector applies"
                            + " cleanly, Mixin reports NO error, and the hook is dead. Repairable by pinning"
                            + " the descriptor, which is provable from that same bytecode: "
                            + String.join("; ", repairs),
                    0, repairs.get(0), true);
        }

        // ---- step 0b: the handler's declared parameter list against the target's --------------
        // This is independent of the @At arithmetic (the mismatch is thrown while the injection
        // point is being applied), so it must run before the empty/unsupported @At gates below.
        // The bare-name-overload rule above keeps precedence: if Mixin's pick can be proven wrong
        // and a pin exists, that is a repair, not a death.
        Detail handlerMismatch = handlerSignatureMismatch(target, candidate);
        if (handlerMismatch != null) {
            return handlerMismatch;
        }

        List<MixinLayoutIndex.AtSpec> ats = candidate.ats();
        if (ats.isEmpty()) {
            // An injector with no @At at all. This is NOT "clean" and NOT "unsupported" -- it is a
            // selector form this layer did not evaluate, and the one outcome it must never produce
            // is silence. MixinExtras routes `constant = @Constant(...)` through its own path;
            // Mixin's own InjectionInfo.parseInjectionPoints is what parses `at` and MixinExtras
            // only delegates to it when the key IS "at" (proven by javap on
            // WrapOperationInjectionInfo.parseInjectionPoints, assessment 11.2).
            //
            // Measured: this fires zero times on fabric-api 0.161.0+26.2, because all 174
            // MixinExtras injectors there carry an explicit @At. The guard stays because that is a
            // property of that bundle, not of MixinExtras -- and because the failure it prevents is
            // a fabricated "OK".
            return new Detail(Result.NO_AT_UNRESOLVED,
                    "this injector declares no @At, so its injection point was never evaluated."
                            + " MixinExtras selects such an injector by `constant = @Constant(...)`, a path"
                            + " this preflight does not resolve. Reported as unresolved: it is neither a"
                            + " confirmed match nor a confirmed loss, and it must never be counted as clean",
                    0, candidate.constantSelector() ? "constant=@Constant(...)" : "<no @At>", false);
        }
        if (ats.stream().anyMatch(a -> !supported(a))) {
            return Detail.unsupported();
        }
        // Slices are resolved by id; an @At without an id uses the unnamed slice, per
        // InjectionPointData (slice id defaults to "").
        MixinLayoutIndex.SliceSpec unnamed = null;
        for (MixinLayoutIndex.SliceSpec s : candidate.slices()) {
            if (s.id() == null || s.id().isEmpty()) {
                unnamed = s;
            }
        }
        // ---- step 1: how many members each selector binds, and whether the choice is decidable ---
        // `targets` is what the match arithmetic below runs over. For a bare-name selector that binds
        // several members it is deliberately ONLY Mixin's own pick, not all of them: Quantifier.DEFAULT
        // has clampedMax == 1, so TargetSelector.runSelector stops at the first match and Mixin injects
        // into that one method only. Counting over every overload claimed a match Mixin can never make.
        // Measured 2026-11-08: meowdding-lib TextRenderablesMixin's
        // `@WrapOperation(method = "renderType", at = @At(INVOKE GlyphRenderTypes.select(DisplayMode)))`
        // targets a class with two `renderType` members; Mixin takes the first (the two-argument
        // overload), whose select call has the two-argument descriptor, so the injector reports
        // "0/1 succeeded" and throws InjectionError -- while this arithmetic, summing over both
        // overloads, said MATCHES=1 and the preflight reported the hook as clean.
        // Constructors are excluded: Mixin's constructor handling is a separate path and the pick rule
        // is not measured for it, so the arithmetic stays with "all members" there.
        TargetSet resolvedTargets = resolveTargets(target, candidate);
        if (resolvedTargets.unresolved()) {
            return Detail.unsupported(); // cannot even bind the selector: not decidable
        }
        List<MethodNode> targets = resolvedTargets.methods();
        List<String> ambiguous = resolvedTargets.ambiguous();
        boolean bareNamePick = resolvedTargets.bareNamePick();

        int total = 0;
        String drift = null;
        String negative = null;
        String firstAt = "";
        for (MixinLayoutIndex.AtSpec at : ats) {
            if (firstAt.isEmpty()) {
                firstAt = at.kind() + " " + at.target();
            }
            MixinLayoutIndex.SliceSpec slice = unnamed;
            if (at.sliceId() != null && !at.sliceId().isEmpty()) {
                slice = null;
                for (MixinLayoutIndex.SliceSpec s : candidate.slices()) {
                    if (at.sliceId().equals(s.id())) {
                        slice = s;
                    }
                }
            }
            for (MethodNode m : targets) {
                List<AbstractInsnNode> insns = instructions(m);
                int max = insns.size() - 1;
                int start = 0;
                int end = max;
                boolean fromFound = true;
                if (slice != null) {
                    if (slice.from() != null) {
                        if (!supported(slice.from())) {
                            return Detail.unsupported();
                        }
                        List<Integer> fm = rawMatches(insns, slice.from());
                        if (fm.isEmpty()) {
                            start = 0;
                            fromFound = false;
                        } else {
                            start = fm.get(0);
                        }
                    }
                    if (slice.to() != null) {
                        if (!supported(slice.to())) {
                            return Detail.unsupported();
                        }
                        List<Integer> tm = rawMatches(insns, slice.to());
                        end = tm.isEmpty() ? start : tm.get(0);
                    }
                }
                if (start > end) {
                    if (negative == null) {
                        negative = at.kind() + " " + at.target();
                    }
                    continue;
                }
                List<Integer> raw = rawMatches(insns, at);
                int inWindow = 0;
                for (Integer i : raw) {
                    if (i >= start && i <= end) {
                        inWindow++;
                    }
                }
                total += scheduledCount(at, inWindow);
                if (fromFound && slice != null && slice.from() != null && !raw.isEmpty() && inWindow == 0
                        && drift == null) {
                    drift = at.kind() + " " + at.target();
                }
            }
        }
        if (negative != null) {
            return new Detail(Result.NEGATIVE_SLICE,
                    "the slice window is negative: 'from' matches after 'to' in the class as loaded"
                            + " (Mixin throws InvalidSliceException for this, regardless of require)",
                    0, negative, false);
        }
        if (total == 0) {
            if (bareNamePick) {
                // The member Mixin targets is known exactly (first in classfile order), so this is a
                // decided NO_TARGET, not an ambiguity. The "no single member is provably live" fact
                // belongs in the same sentence because it explains why no retarget is offered.
                String extra = ambiguous.isEmpty()
                        ? ""
                        : " (no member of that name is provably the live one either, so no descriptor"
                                + " can be proven as the right pin)";
                return new Detail(Result.NO_TARGET,
                        "the bare-name selector resolves to several members of that name and Mixin's"
                                + " Quantifier.DEFAULT (clampedMax == 1) injects into the FIRST in"
                                + " classfile order only; the instruction this injector selects is not in"
                                + " that member, so Mixin reports 0 callbacks and fails the required count"
                                + extra,
                        0, firstAt, true);
            }
            if (!ambiguous.isEmpty()) {
                // A selector this step could not narrow to a single deterministic member (a wildcard
                // mixed with a bare name). Reporting plain NO_TARGET would name a symptom while
                // hiding the one fact that explains it, so both are stated.
                return new Detail(Result.OVERLOAD_NOT_DECIDABLE,
                        "no instruction matched, and the bare-name selector(s) " + ambiguous
                                + " resolve to several members of that name of which NO single one is"
                                + " provably the live one (several have callers in the class's own bytecode,"
                                + " or none does). Which member Mixin took cannot be proven here, so this"
                                + " injector is refused rather than repaired",
                        0, firstAt, true);
            }
            return new Detail(Result.NO_TARGET,
                    "the instruction this injector selects does not exist, or is not inside the"
                            + " @Slice window, in the Minecraft class the game is about to load",
                    0, firstAt, false);
        }
        if (drift != null) {
            return new Detail(Result.SILENT_SLICE_DRIFT,
                    "a @Slice anchor no longer matches, so Mixin silently widens the window to the whole"
                            + " method; the injector still fires, but possibly at a different instruction"
                            + " than it was written for",
                    0, drift, false);
        }
        return new Detail(Result.MATCHES, "", total, firstAt, false);
    }

    /**
     * The members Mixin's own quantifier selects for every selector of a candidate, resolved with the
     * same rule the {@code @At} arithmetic uses: a descriptor-pinned selector binds that one member, a
     * bare name binds every overload, and Mixin's single-target pick (first in classfile order) is used
     * for a bare name.
     *
     * <p>Shared by the {@code @At} arithmetic and the {@code @ModifyConstant} arithmetic so the two
     * cannot disagree about which member Mixin injects into.
     */
    private record TargetSet(List<MethodNode> methods, List<String> ambiguous, boolean bareNamePick,
            boolean unresolved) {}

    private static TargetSet resolveTargets(ClassNode target, MixinLayoutIndex.Candidate candidate) {
        List<MethodNode> targets = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        boolean bareNamePick = false;
        for (String selector : candidate.selectors()) {
            List<MethodNode> resolved = selectors(target, selector);
            if (resolved.isEmpty()) {
                return new TargetSet(List.of(), List.of(), false, true);
            }
            String bareName = selector == null ? "" : selector.trim();
            boolean constructor = bareName.startsWith("<");
            OverloadChoice choice = constructor ? null : overloadChoice(target, selector);
            if (choice != null) {
                targets.add(choice.mixinPicks());
                bareNamePick = true;
                if (!choice.decidable()) {
                    // Several members of this name exist and no single one is provably the live one:
                    // several have callers, or none does. Nothing may be rewritten here, so this is
                    // recorded and surfaced only if the arithmetic below cannot decide the injector
                    // either -- otherwise it would be a false positive on an injector that works.
                    ambiguous.add(selector);
                }
            } else {
                targets.addAll(resolved);
            }
        }
        return new TargetSet(List.copyOf(targets), List.copyOf(ambiguous), bareNamePick, false);
    }

    /**
     * The {@code @ModifyReturnValue} handler contract, read from Mixin's own
     * {@code ModifyReturnValueInjector.injectReturnValueModifier} and {@code Injector.validateParams}.
     *
     * <p>The expected handler parameter list is {@code [target return type] + target arguments}, in
     * that order, and the handler's return type must be the target's. Mixin lets a handler stop early
     * (it simply captures fewer target arguments), but every parameter it <b>does</b> declare is
     * compared with {@link Type#equals}: there is no boxing, no assignability and no implicit
     * conversion. The one explicit escape is {@code @Coerce}, which only permits a subtype-to-
     * supertype widening; {@code checkCoerce} throws for anything else. A MixinExtras sugar parameter
     * is rewritten by MixinExtras before Mixin validates the handler, so the class file's descriptor
     * is not the validated one. Both cases are refused here ({@link
     * MixinLayoutIndex.Candidate#handlerShapeSpecial()}), never guessed.
     *
     * <p>Why a mismatch is a decided death rather than an unresolved anchor: with a bound target
     * member, either the injector reaches an injection point and {@code validateParams} throws, or it
     * reaches none and the hook is dead already; a required config additionally raises its own
     * {@code InjectionError}. There is no third outcome in which the hook works. The method therefore
     * returns a {@link Result#HANDLER_MISMATCH} only when it can name a single bound member and an
     * actual unequal type; every other shape (several members, unresolved selector, sugar, coercion)
     * returns null and is left to the existing passes.
     */
    private static Detail handlerSignatureMismatch(ClassNode target, MixinLayoutIndex.Candidate candidate) {
        if (candidate.handlerShapeSpecial()) {
            return null;
        }
        boolean modifyReturnValue = "ModifyReturnValue".equals(candidate.injectorKind());
        boolean wrapOperation = "WrapOperation".equals(candidate.injectorKind());
        if (!modifyReturnValue && !wrapOperation) {
            return null;
        }
        TargetSet resolved = resolveTargets(target, candidate);
        if (resolved.unresolved() || resolved.methods().size() != 1) {
            return null;
        }
        MethodNode member = resolved.methods().get(0);
        Type handlerReturn = Type.getReturnType(candidate.injectorDesc());
        Type[] handlerArgs = Type.getArgumentTypes(candidate.injectorDesc());

        List<String> mismatches = handlerShapeProblems(candidate.injectorKind(), member, handlerReturn, handlerArgs);
        if (mismatches.isEmpty()) {
            return null;
        }
        // A different member of the same name may accept this handler exactly. Then the fact is an
        // overload-selection question (the repair pass owns it), not a type conversion, and this
        // pass must not turn a pinnable hook into a disable. Measured corpus: 1 such hook (Copycats
        // shouldRenderFace) and it is already repaired by pinning.
        for (String selector : candidate.selectors()) {
            for (MethodNode other : selectors(target, selector)) {
                if (other != member && handlerShapeProblems(candidate.injectorKind(), other, handlerReturn,
                        handlerArgs).isEmpty()) {
                    return null;
                }
            }
        }
        return new Detail(Result.HANDLER_MISMATCH,
                "@" + candidate.injectorKind() + " validates the handler positionally against the target"
                        + " method: " + contract(candidate.injectorKind()) + ". " + String.join("; ", mismatches)
                        + ". Mixin has no implicit conversion between these declared types (only an explicit"
                        + " @Coerce subtype widening is accepted), and this hook declares no @Coerce;"
                        + " comparing the host's descriptor with the handler's is therefore already the whole"
                        + " decision. The mismatch is thrown as an InvalidInjectionException while the"
                        + " injection point is applied, so the hook cannot be made to work by any change to"
                        + " the @At: it is neutralised by name rather than left as an unactionable crash",
                0, "handler " + candidate.injectorDesc(), false);
    }

    private static String contract(String kind) {
        return "ModifyReturnValue".equals(kind)
                ? "the handler's parameters must be [original return value] + the target's arguments, in"
                        + " order, and its return type must be the target's"
                : "the parameters after the Operation parameter must be the target's arguments, in order"
                        + " (the wrapped call's own arguments and Operation precede them)";
    }

    /**
     * Why the handler's declared parameters cannot be the list Mixin builds for this member, or an
     * empty list when they can.
     *
     * <p>{@code @ModifyReturnValue}: {@code [member return value] + member arguments}, prefix rule.
     * <p>{@code @WrapOperation}: the parameters after the {@code Operation} parameter are the target
     * member's arguments, prefix rule. The wrapped call's own arguments before {@code Operation} are
     * not compared here (they come from the selected instruction, not from the handler's declaration
     * alone); a mismatch there is outside this rule's proof, so the hook is left alone.
     */
    private static List<String> handlerShapeProblems(String kind, MethodNode member, Type handlerReturn,
            Type[] handlerArgs) {
        if ("WrapOperation".equals(kind)) {
            Type operation = Type.getObjectType("com/llamalad7/mixinextras/injector/wrapoperation/Operation");
            int operationIndex = -1;
            for (int i = 0; i < handlerArgs.length; i++) {
                if (handlerArgs[i].equals(operation)) {
                    operationIndex = i;
                    break;
                }
            }
            if (operationIndex < 0) {
                return List.of(); // not the modelled MixinExtras shape: do not claim a mismatch
            }
            Type[] targetArgs = Type.getArgumentTypes(member.desc);
            List<String> mismatches = new ArrayList<>();
            int tail = handlerArgs.length - operationIndex - 1;
            for (int i = 0; i < Math.min(tail, targetArgs.length); i++) {
                if (!handlerArgs[operationIndex + 1 + i].equals(targetArgs[i])) {
                    mismatches.add("parameter " + (operationIndex + 1 + i) + " is "
                            + handlerArgs[operationIndex + 1 + i].getClassName() + " but target argument "
                            + i + " of " + member.name + member.desc + " is " + targetArgs[i].getClassName());
                }
            }
            if (tail > targetArgs.length) {
                mismatches.add("the handler declares " + (tail - targetArgs.length)
                        + " parameter(s) beyond the target's arguments after Operation");
            }
            return mismatches;
        }

        Type targetReturn = Type.getReturnType(member.desc);
        Type[] targetArgs = Type.getArgumentTypes(member.desc);
        List<String> mismatches = new ArrayList<>();
        if (!handlerReturn.equals(targetReturn)) {
            mismatches.add("the handler returns " + handlerReturn.getClassName() + " but "
                    + member.name + member.desc + " returns " + targetReturn.getClassName());
        }
        if (handlerArgs.length == 0) {
            mismatches.add("the handler declares no parameter for the original return value");
        }
        int expectedCount = targetArgs.length + 1;
        for (int i = 0; i < Math.min(handlerArgs.length, expectedCount); i++) {
            Type expected = i == 0 ? targetReturn : targetArgs[i - 1];
            if (!handlerArgs[i].equals(expected)) {
                String where = i == 0 ? "the original return value" : "target argument " + (i - 1);
                mismatches.add("parameter " + i + " is " + handlerArgs[i].getClassName()
                        + " but " + where + " of " + member.name + member.desc + " is "
                        + expected.getClassName());
            }
        }
        if (handlerArgs.length > expectedCount) {
            mismatches.add("the handler declares " + (handlerArgs.length - expectedCount)
                    + " parameter(s) beyond the original return value and the target's arguments");
        }
        return mismatches;
    }

    /**
     * The {@code @ModifyConstant} arithmetic: does the constant this injector selects occur in the
     * member(s) Mixin will inject into?
     *
     * <p>This is Mixin's own rule, read from {@code BeforeConstant}, not an approximation:
     *
     * <ul>
     *   <li>the injection point is the {@code @Constant} discriminator, or - when the annotation wrote
     *       none - <b>every constant of the handler's return type</b>
     *       ({@code BeforeConstant.validateDiscriminator} keeps {@code matchByType} as the return
     *       type);</li>
     *   <li>a value is matched by {@code Object.equals} on the boxed constant ({@code Float.equals}
     *       compares bits, so {@code 0.0f} and {@code -0.0f} are different) or by type when there is
     *       no discriminator;</li>
     *   <li>the constant opcodes are the ones {@code Bytecode.isConstant} accepts (LDC, the
     *       {@code *CONST_*} family, BIPUSH/SIPUSH, ACONST_NULL and CHECKCAST/INSTANCEOF class
     *       literals);</li>
     *   <li>{@code ordinal} selects the N-th match (0-based) and a window with fewer than N+1 matches
     *       schedules nothing, exactly as {@link #scheduledCount} treats an {@code @At.ordinal}.</li>
     * </ul>
     *
     * <p>Refused (never guessed) when the annotation uses a form this model does not cover:
     * {@code expandZeroConditions}, more than one {@code @Constant}, a non-empty {@code slice} on the
     * constant or the injector, or a selector that binds no member. A wildcard selector is likewise
     * unresolved, not dead. Everything else has a provable answer: zero matches is a decided
     * {@code NO_TARGET}, which the disable pass acts on; a non-zero count is {@code MATCHES}.
     */
    private static Detail analyseConstant(ClassNode target, MixinLayoutIndex.Candidate candidate) {
        MixinLayoutIndex.ConstantSpec spec = candidate.constant();
        if (spec == null) {
            return Detail.unsupported();
        }
        if (spec.expandZeroConditions() || spec.multiple() || !candidate.slices().isEmpty()
                || (spec.slice() != null && !spec.slice().isEmpty())) {
            return Detail.unsupported();
        }
        TargetSet resolved = resolveTargets(target, candidate);
        if (resolved.unresolved()) {
            return Detail.unsupported();
        }
        String handlerReturn = Type.getReturnType(candidate.injectorDesc()).getDescriptor();
        if ("V".equals(handlerReturn)) {
            return Detail.unsupported();
        }
        int total = 0;
        List<String> methodNames = new ArrayList<>();
        List<String> present = new ArrayList<>();
        List<String> alternative = new ArrayList<>();
        for (MethodNode member : resolved.methods()) {
            methodNames.add(member.name + member.desc);
            int matches = constantMatches(member, spec, handlerReturn);
            total += matches;
            if (matches == 0) {
                present.addAll(describeConstantsOfType(member, spec, handlerReturn));
                if (resolved.bareNamePick()) {
                    alternative.addAll(otherOverloadsContaining(target, candidate, member, spec, handlerReturn));
                }
            }
        }
        String constant = describeConstant(spec, handlerReturn);
        String where = String.join(", ", methodNames);
        if (total > 0) {
            return new Detail(Result.MATCHES, "", total, "constant " + constant, resolved.bareNamePick());
        }
        StringBuilder why = new StringBuilder();
        why.append("the constant this injector modifies (").append(constant)
                .append(") occurs in ").append(where)
                .append(" zero times, so Mixin finds no injection point and the required callback count"
                        + " cannot be met");
        if (!present.isEmpty()) {
            why.append("; the same member contains ").append(String.join(", ", present))
                    .append(" of that type instead");
        }
        if (!alternative.isEmpty()) {
            why.append("; the constant does occur in another overload this bare-name selector does not"
                    + " name (").append(String.join(", ", alternative)).append("), but a constant"
                    + " modifier is never retargeted across members by value alone: the value has no"
                    + " member identity, so such a move would be a guess");
        }
        return new Detail(Result.NO_TARGET, why.toString(), 0, "constant " + constant,
                resolved.bareNamePick());
    }

    /** The number of injection points {@code BeforeConstant} schedules in one member. */
    private static int constantMatches(MethodNode member, MixinLayoutIndex.ConstantSpec spec,
            String handlerReturn) {
        int inWindow = 0;
        for (AbstractInsnNode insn : instructions(member)) {
            Object value = constantValue(insn);
            if (value != null && constantMatchesValue(value, spec, handlerReturn)) {
                inWindow++;
            }
        }
        int ordinal = spec.ordinal();
        return ordinal >= 0 && inWindow <= ordinal ? 0 : inWindow;
    }

    /**
     * {@code BeforeConstant.matchesConstantInsn}. The all-null spec means "no discriminator": Mixin
     * keeps {@code matchByType = handler return type} and therefore matches every constant of that
     * type. A written discriminator matches exactly one constant kind.
     */
    private static boolean constantMatchesValue(Object value, MixinLayoutIndex.ConstantSpec spec,
            String handlerReturn) {
        boolean discriminated = spec.nullValue() != null || spec.intValue() != null
                || spec.floatValue() != null || spec.longValue() != null || spec.doubleValue() != null
                || spec.stringValue() != null || spec.classValue() != null;
        boolean byType = !discriminated;
        if (value instanceof NullConstant) {
            return Boolean.TRUE.equals(spec.nullValue()) || (byType && "Ljava/lang/Object;".equals(handlerReturn));
        }
        if (value instanceof Integer i) {
            return i.equals(spec.intValue()) || (byType && "I".equals(handlerReturn));
        }
        if (value instanceof Float f) {
            return f.equals(spec.floatValue()) || (byType && "F".equals(handlerReturn));
        }
        if (value instanceof Long l) {
            return l.equals(spec.longValue()) || (byType && "J".equals(handlerReturn));
        }
        if (value instanceof Double d) {
            return d.equals(spec.doubleValue()) || (byType && "D".equals(handlerReturn));
        }
        if (value instanceof String s) {
            return s.equals(spec.stringValue()) || (byType && "Ljava/lang/String;".equals(handlerReturn));
        }
        if (value instanceof Type t) {
            return (spec.classValue() != null && t.getInternalName().equals(spec.classValue()))
                    || (byType && "Ljava/lang/Class;".equals(handlerReturn));
        }
        return false;
    }

    /** A constant literal whose value is {@code null}; distinct from "no constant". */
    private enum NullConstant {
        INSTANCE
    }

    /**
     * {@code Bytecode.isConstant}/{@code Bytecode.getConstant} over the instruction list, returning the
     * boxed value or {@code null} when the instruction is not a constant. Kept here instead of calling
     * Mixin's class so the bootstrap stays free of a compile-time Mixin dependency; the opcode set and
     * boxing are the same.
     */
    private static Object constantValue(AbstractInsnNode insn) {
        if (insn == null) {
            return null;
        }
        int opcode = insn.getOpcode();
        if (opcode < 0) {
            return null;
        }
        if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc) {
            return ldc.cst;
        }
        if (insn instanceof org.objectweb.asm.tree.IntInsnNode intInsn) {
            return opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH
                    ? Integer.valueOf(intInsn.operand) : null;
        }
        if (insn instanceof TypeInsnNode type && opcode >= Opcodes.CHECKCAST) {
            return org.objectweb.asm.Type.getObjectType(type.desc);
        }
        if (opcode == Opcodes.ACONST_NULL) {
            return NullConstant.INSTANCE;
        }
        if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
            return Integer.valueOf(opcode - Opcodes.ICONST_0);
        }
        if (opcode == Opcodes.LCONST_0 || opcode == Opcodes.LCONST_1) {
            return Long.valueOf(opcode - Opcodes.LCONST_0);
        }
        if (opcode >= Opcodes.FCONST_0 && opcode <= Opcodes.FCONST_2) {
            return Float.valueOf(opcode - Opcodes.FCONST_0);
        }
        if (opcode == Opcodes.DCONST_0 || opcode == Opcodes.DCONST_1) {
            return Double.valueOf(opcode - Opcodes.DCONST_0);
        }
        return null;
    }

    /** The constants of the handler's return type that ARE present, for the NO_TARGET explanation. */
    private static List<String> describeConstantsOfType(MethodNode member, MixinLayoutIndex.ConstantSpec spec,
            String handlerReturn) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (AbstractInsnNode insn : instructions(member)) {
            Object value = constantValue(insn);
            if (value == null || value instanceof NullConstant || out.size() >= 6) {
                continue;
            }
            if (constantMatchesValue(value, spec, handlerReturn)) {
                continue;
            }
            if (constantDescriptor(value).equals(handlerReturn)) {
                out.add(constantText(value));
            }
        }
        return List.copyOf(out);
    }

    /** Same-name overloads that DO contain the constant; reported, never acted on (see the rule). */
    private static List<String> otherOverloadsContaining(ClassNode target, MixinLayoutIndex.Candidate candidate,
            MethodNode chosen, MixinLayoutIndex.ConstantSpec spec, String handlerReturn) {
        List<String> out = new ArrayList<>();
        for (String selector : candidate.selectors()) {
            for (MethodNode overload : selectors(target, selector)) {
                if (overload == chosen || overload.name.equals(chosen.name) && overload.desc.equals(chosen.desc)) {
                    continue;
                }
                if (constantMatches(overload, spec, handlerReturn) > 0) {
                    out.add(overload.name + overload.desc);
                }
            }
        }
        return out;
    }

    /** The handler's return type (the type {@code BeforeConstant} matches by default), as a descriptor. */
    private static String constantDescriptor(Object value) {
        if (value instanceof Integer) {
            return "I";
        }
        if (value instanceof Float) {
            return "F";
        }
        if (value instanceof Long) {
            return "J";
        }
        if (value instanceof Double) {
            return "D";
        }
        if (value instanceof String) {
            return "Ljava/lang/String;";
        }
        if (value instanceof org.objectweb.asm.Type) {
            return "Ljava/lang/Class;";
        }
        return "Ljava/lang/Object;";
    }

    private static String constantText(Object value) {
        if (value instanceof org.objectweb.asm.Type t) {
            return "class " + t.getInternalName();
        }
        if (value instanceof String s) {
            return "String \"" + s + "\"";
        }
        return constantTypeName(constantDescriptor(value)) + " " + value;
    }

    private static String constantTypeName(String descriptor) {
        return switch (descriptor) {
            case "I" -> "int";
            case "F" -> "float";
            case "J" -> "long";
            case "D" -> "double";
            case "Ljava/lang/String;" -> "String";
            case "Ljava/lang/Class;" -> "Class";
            default -> descriptor;
        };
    }

    private static String describeConstant(MixinLayoutIndex.ConstantSpec spec, String handlerReturn) {
        if (spec.nullValue() != null) {
            return "null (nullValue=" + spec.nullValue() + ")";
        }
        if (spec.intValue() != null) {
            return "int " + spec.intValue();
        }
        if (spec.floatValue() != null) {
            return "float " + spec.floatValue();
        }
        if (spec.longValue() != null) {
            return "long " + spec.longValue();
        }
        if (spec.doubleValue() != null) {
            return "double " + spec.doubleValue();
        }
        if (spec.stringValue() != null) {
            return "String \"" + spec.stringValue() + "\"";
        }
        if (spec.classValue() != null) {
            return "class " + spec.classValue();
        }
        return "every " + constantTypeName(handlerReturn) + " constant (no discriminator in the"
                + " @Constant, so Mixin matches the handler's return type)";
    }

    static List<String> describeSlice(MixinLayoutIndex.SliceSpec slice) {
        if (slice == null) {
            return Collections.emptyList();
        }
        List<String> parts = new ArrayList<>();
        if (slice.from() != null) {
            parts.add("from " + slice.from().kind() + " " + slice.from().target());
        }
        if (slice.to() != null) {
            parts.add("to " + slice.to().kind() + " " + slice.to().target());
        }
        return parts;
    }
}
