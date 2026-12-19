package dev.forbric.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.neoforged.fml.jarcontents.JarContents;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * The opt-in half of the overload rule: instead of only <em>naming</em> the dead pick, repoint the
 * mod's own selector at the member that is actually called.
 *
 * <h2>Where a bare-name selector lives (this is not the mixin config)</h2>
 * The selector is the {@code method = ...} member of the injector annotation on the mixin
 * <b>class</b>: {@code @WrapOperation(method = "bake", at = @At(...))}. A {@code *.mixins.json} carries
 * {@code package} / {@code plugin} / {@code refmap} / {@code mixins} / {@code injectors} / {@code overwrites}
 * and <b>no member selectors at all</b> (MixinConfig.java:78-152 is the whole member list). So
 * rewriting the config text cannot pin a descriptor.
 *
 * <p>What the config <b>does</b> carry is {@code refmap} -- and Mixin applies the refmap to the raw
 * selector string <em>before</em> parsing it:
 *
 * <pre>
 *   // InjectionInfo.parseSelectors (InjectionInfo.java:419-422)
 *   TargetSelector.parse(Annotations.&lt;String&gt;getValue(this.annotation, "method", false), this, selectors);
 *   // TargetSelector.parse(String,ISelectorContext) -&gt; MemberInfo.parse(input, context)
 *   // MemberInfo.parse (MemberInfo.java:883-895)
 *   if (context != null) { name = context.remap(name); }
 *   int parenPos = name.indexOf('(');
 *   if (parenPos &gt; -1) { desc = name.substring(parenPos); name = name.substring(0, parenPos); }
 *
 *   // AnnotatedMethodInfo.remap (AnnotatedMethodInfo.java:96-102) -&gt; the config's refMapper
 *   // MixinTargetContext.getReferenceMapper() (MixinTargetContext.java:1305) -&gt; MixinInfo.getParent().getReferenceMapper()
 *   // MixinConfig.getReferenceMapper() (MixinConfig.java:1183)
 * </pre>
 *
 * <p>So a refmap entry whose <b>value</b> is a full descriptor-bearing selector turns the bare name
 * {@code "bake"} into {@code "bake(Lnet/...;)Lnet/...;"} and Mixin's own parser then pins the
 * overload. The refmap resource is named by the config, the config is read from the mod file's own
 * contents, and the mod file's contents are a {@code CompositeJarContents} whose <b>later</b> delegate
 * wins ({@code CompositeJarContents}: "The delegation is last to first, which means the content in
 * later delegates takes priority") -- and {@link FabricModFileReader} passes
 * {@code List.of(jar, overlay)}. Writing the repaired config into the overlay therefore shadows the
 * mod's own config, which is the mechanism the diagnosis layer declined to apply.
 *
 * <h2>When the repair is allowed to fire</h2>
 * Both branches require that the injector is <b>provably not doing its job today</b>, because the
 * alternative -- moving a hook that currently fires -- is the one thing this project forbids. Every
 * condition is generic; none of them mentions a mod, a Minecraft class or a member by name.
 *
 * <table>
 *   <caption>branches</caption>
 *   <tr><th>branch</th><th>requires</th><th>why it is safe</th></tr>
 *   <tr>
 *     <td>{@code ALREADY-FAILING}</td>
 *     <td>every {@code @At} resolves inside the <b>member Mixin picked</b> = <b>false</b>, and
 *         every {@code @At} resolves inside the called member = <b>true</b></td>
 *     <td>Mixin's own required-callback count already fails (or, for {@code require == 0}, the
 *         injector already injects nothing). There is no working hook to move.</td>
 *   </tr>
 *   <tr>
 *     <td>{@code DEAD-TODAY}</td>
 *     <td>every {@code @At} resolves inside the picked member = <b>true</b> (Mixin is silent), every
 *         {@code @At} resolves inside the called member = <b>true</b>, and the picked member's exact
 *         {@code name+descriptor} is invoked <b>nowhere</b> in the whole game jar</td>
 *     <td>Mixin is silent today, and the member it placed the hook in cannot be executed, so the hook
 *         is dead -- the failure class {@code JE26.2-lifecycle-interface-map.md} 7.1.14 records. The
 *         instrumentation it could see at runtime is the empty set.</td>
 *   </tr>
 * </table>
 *
 * <p>The whole-jar condition in {@code DEAD-TODAY} exists because the diagnosis' liveness test is
 * intra-class and measurably over-reports deadness: of 608 such rows in the patched jar, 424 picked
 * members <b>are</b> invoked from elsewhere (mostly through interfaces). See
 * {@link GameInvocationIndex}. Without it, this repair would move 424 live hooks.
 *
 * <h2>Default</h2>
 * On, with two branches: {@code ANCHOR-UNIQUE} (the injector's own {@code @At} identifies the member)
 * and {@code DEAD-TODAY} (Mixin's picked member is invoked nowhere in the whole game jar, so the hook
 * is provably dead). {@code ALREADY-FAILING} stays opt-in: measured 2026-11-08 on the SkyBlock Enhanced
 * pack it pinned sodium-extra's {@code addBreakingBlockEffect} to an overload with a different argument
 * list and Mixin rejected the handler ("Invalid descriptor on ... @Inject"). The handler-shape guard now
 * refuses that case, but that branch still needs its own corpus validation before it may run here.
 * {@code -Dforbric.bootstrap.mixinRepair=true} enables all branches; {@code =off} disables the class.
 */
final class MixinSelectorRepair {

    static final String PROP = "forbric.bootstrap.mixinRepair";

    /** {@code configEntry|selector} -> the pinned selector, for the preflight to report the truth. */
    private static final Map<String, String> REPAIRED = new ConcurrentHashMap<>();

    /**
     * {@code configEntry|selector} -> this pass's decision, including the ones that are NOT a repair.
     *
     * <p>This is the single source of truth the disable pass reads. Before it existed, the two passes
     * decided the same hook independently: this one could refuse a pin (a handler whose descriptor
     * cannot accept the called member, an @At the pin would not satisfy, a picked member that is in
     * fact invoked), while {@link MixinHookDisable} derived the same hook as dead from the un-repaired
     * annotation and disabled it anyway. A refusal is a decision and must travel with its reason, or
     * the log tells two contradictory stories about one hook.
     */
    private static final Map<String, Decision> DECISIONS = new ConcurrentHashMap<>();

    /**
     * {@code configEntry|mixinClass|selector} -> the member a pin chose.
     *
     * <p>A refmap entry maps ONE selector string to ONE descriptor. Measured 2026-11-22 on
     * skyblock-api's HudMixin: the same selector {@code extractHotbarAndDecorations} is used by four
     * injectors whose call edges now live in four different methods. Three of them were "repairable"
     * in isolation and the fourth was not; writing the last pin would have pointed all four at one
     * method, converting three silent hooks into Mixin {@code InjectionError}s the moment the disable
     * pass stopped masking them. A selector that needs more than one descriptor is therefore refused
     * as a whole (see {@link #CONFLICTED}).
     */
    private static final Map<String, String> PIN_BY_KEY = new ConcurrentHashMap<>();
    private static final Set<String> REFUSED_KEYS = ConcurrentHashMap.newKeySet();
    private static final Set<String> CONFLICTED = ConcurrentHashMap.newKeySet();

    /**
     * Records a computed pin, or reports that the same selector already needs a different member.
     *
     * @return true when the pin is still self-consistent
     */
    private static boolean recordPin(String configName, String mixinDisplay, String selector, String pinned) {
        String k = configName + "|" + mixinDisplay + "|" + selector;
        if (REFUSED_KEYS.contains(k)) {
            // Another injector with the same selector was refused. Pinning the string would change
            // what that injector resolves to as well, so the whole selector has to stay untouched.
            CONFLICTED.add(k);
            return false;
        }
        String previous = PIN_BY_KEY.putIfAbsent(k, pinned);
        if (previous != null && !previous.equals(pinned)) {
            CONFLICTED.add(k);
            return false;
        }
        return true;
    }

    /** One config's decision for one selector. A refusal is as much a decision as a pin. */
    record Decision(String pinned, String reason, boolean hookLive) {
        boolean repaired() {
            return pinned != null && !pinned.isBlank();
        }
    }

    /**
     * Normalises the whitespace Mixin itself ignores, and keys the hook by its OWN identity: the mixin
     * class is part of the key because one config can declare two mixins that use the same bare-name
     * selector against different targets. Without it, repairing one would mark the other as repaired.
     */
    private static String key(String configEntry, String mixinClass, String selector) {
        return configEntry + "|" + mixinClass + "|"
                + (selector == null ? "" : selector.replaceAll("\\s", ""));
    }

    private static void record(String configEntry, String mixinClass, String selector, String pinned,
            String reason, boolean hookLive) {
        DECISIONS.put(key(configEntry, mixinClass, selector), new Decision(pinned, reason, hookLive));
    }

    /** What this pass decided for that selector, or {@code null} when the selector was not owed a choice. */
    static Decision decision(String configEntry, String mixinClass, String selector) {
        return DECISIONS.get(key(configEntry, mixinClass, selector));
    }

    private MixinSelectorRepair() {}

    /**
     * On by default, with the {@code ANCHOR-UNIQUE} and {@code DEAD-TODAY} branches.
     *
     * <p>{@code ANCHOR-UNIQUE} can only fire when Mixin's picked member does not satisfy the injector's
     * own {@code @At} and exactly one other member does, so it cannot move a hook that currently fires.
     * {@code DEAD-TODAY} requires the picked member to be invoked nowhere in the whole game jar, so the
     * hook is provably dead before the pin is offered. Both were measured on the target pack: the
     * {@code DEAD-TODAY} branch pinned 3 bare-name selectors, and each was previously disabled by
     * {@link MixinHookDisable} as dead.
     *
     * <p>{@code -Dforbric.bootstrap.mixinRepair=off} disables the class; {@code =true}/{@code =broad}
     * additionally allows {@code ALREADY-FAILING} (see {@link #broad()}).
     */
    static boolean enabled() {
        String value = System.getProperty(PROP);
        return value == null || !("off".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value));
    }

    /**
     * The {@code ALREADY-FAILING} branch, opt-in.
     *
     * <p>Measured 2026-11-08, sodium-extra's handler was pinned to a member whose argument list it does
     * not match and Mixin rejected it. The handler-shape guard now refuses that case, but this branch
     * still needs corpus validation before it may run everywhere.
     */
    static boolean broad() {
        String value = System.getProperty(PROP);
        return value != null && ("true".equalsIgnoreCase(value) || "broad".equalsIgnoreCase(value));
    }

    /**
     * Whether this selector, in this config, was repointed by this run.
     *
     * <p>{@link MixinLayoutPreflight} asks, because its own input is the <b>un-repaired</b> mod jar: it
     * reads annotations, and the repair lives in a synthesised refmap it never sees. Without this the
     * log would report {@code DEAD_OVERLOAD_SELECTED} for a hook that is about to be repaired -- a
     * report that contradicts what Mixin is given, which is worse than no report.
     */
    static boolean isRepaired(String configEntry, String mixinClass, String selector) {
        return REPAIRED.containsKey(key(configEntry, mixinClass, selector));
    }

    static String repairedSelector(String configEntry, String mixinClass, String selector) {
        return REPAIRED.get(key(configEntry, mixinClass, selector));
    }

    /** One config that must be shadowed, with the refmap resource it now names. */
    record Entry(String configName, byte[] configBytes, String refmapName, byte[] refmapBytes,
            List<String> applied, List<String> refused) {}

    /**
     * Builds the repaired configs for one mod jar.
     *
     * <p>Every failure is a refusal for one config, never an exception out of discovery: a repair that
     * cannot be proven must leave the mod exactly as it is.
     */
    static List<Entry> build(JarContents jar, String source, String modId, List<String> configNames,
            java.nio.file.Path overlayRoot) {
        List<Entry> out = new ArrayList<>();
        if (!enabled() || configNames == null || configNames.isEmpty()) {
            return out;
        }
        GameClassSources.Source game = GameClassSources.resolve();
        if (game == null) {
            Trace.warn("mixin-repair: the game's class files could not be located, so no selector can be"
                    + " proved against them; no repair is attempted for " + modId);
            return out;
        }
        for (String configName : configNames) {
            List<String> refused = new ArrayList<>();
            try {
                Entry entry = buildOne(jar, source, modId, configName, game, refused, overlayRoot);
                if (entry != null) {
                    out.add(entry);
                } else if (!refused.isEmpty()) {
                    // "Nothing was repaired" must never be indistinguishable from "nothing was
                    // considered": a refusal is the rule working, and it is reported as such.
                    Trace.info("mixin-repair: " + modId + " config " + configName + ": no selector was"
                            + " repointed (" + refused.size() + " candidate(s) refused)");
                    if (refused.size() > 8) {
                        refused = new ArrayList<>(refused.subList(0, 8));
                    }
                    for (String line : refused) {
                        Trace.info("    NOT REPAIRED " + line);
                    }
                }
            } catch (Throwable t) {
                Trace.warn("mixin-repair: " + modId + " config " + configName + " could not be repaired"
                        + " and is left exactly as the mod shipped it: " + t);
            }
        }
        return out;
    }

    private static Entry buildOne(JarContents jar, String source, String modId, String configName,
            GameClassSources.Source game, List<String> outerRefused, java.nio.file.Path overlayRoot)
            throws IOException {
        // Read the OVERLAY copy first when one exists. The mixin-config normalisation pass runs before
        // this one and rewrites the same config (it drops Forge-only overwrite policy so Fabric accessor
        // mixins keep their semantics). Reading the mod jar instead and writing the result back
        // silently discarded that edit — measured 2026-11-08: the overlay config lost
        // overwrites.requireAnnotations and the world-load reload then stalled, which is exactly the
        // shape 0z spent a day on.
        byte[] raw = null;
        if (overlayRoot != null) {
            java.nio.file.Path shadow = overlayRoot.resolve(configName);
            if (java.nio.file.Files.isRegularFile(shadow)) {
                raw = java.nio.file.Files.readAllBytes(shadow);
            }
        }
        if (raw == null) {
            raw = jar.readFile(configName);
        }
        if (raw == null) {
            return null;
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        Object parsed = Json.parse(text);
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            Trace.warn("mixin-repair: " + configName + " is not a JSON object; not repaired");
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) rawMap;
        String pkg = Json.optString(config, "package");
        if (pkg == null) {
            pkg = "";
        }

        // Every list is repaired, not only the one this dist selects: the repair is inert on a side
        // that does not select the mixin, and a client config repaired here costs nothing on a server.
        List<String> names = new ArrayList<>();
        collect(names, config.get("mixins"));
        collect(names, config.get("server"));
        collect(names, config.get("client"));

        // mixin class ref -> selector -> pinned selector
        Map<String, Map<String, String>> mappings = new LinkedHashMap<>();
        // mixin class AS THE CONFIG NAMES IT -> selector -> pinned selector. This is the identity the
        // decisions and REPAIRED are keyed by (the same value MixinLayoutIndex puts in
        // Candidate.mixinClass), so a decision can never be matched to a different mixin that happens
        // to use the same selector name in the same config.
        Map<String, Map<String, String>> pinnedByDisplay = new LinkedHashMap<>();
        List<String> applied = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        for (String name : names) {
            try {
                repairMixinClass(jar, pkg, configName, name, game, mappings, pinnedByDisplay, applied, refused);
            } catch (Throwable t) {
                refused.add(name + ": could not be read (" + t + ")");
            }
        }
        if (mappings.isEmpty()) {
            outerRefused.addAll(refused);
            if (refused.isEmpty()) {
                outerRefused.add("no bare-name selector in this config resolves to a member Mixin does"
                        + " not pick, so there is nothing to repoint");
            }
            return null;
        }

        // One selector string can be used by several injectors, and a single refmap entry can only
        // name one descriptor. Any selector this config pinned to more than one member is dropped as a
        // whole: keeping the last pin would point the other injectors at the wrong method, which Mixin
        // reports as an InjectionError once they are no longer masked by a disable.
        List<String> conflictedSelectors = new ArrayList<>();
        String conflictPrefix = configName + "|";
        for (String k : CONFLICTED) {
            if (!k.startsWith(conflictPrefix)) {
                continue;
            }
            String rest = k.substring(conflictPrefix.length());
            int bar = rest.indexOf('|');
            if (bar < 0) {
                continue;
            }
            String cls = rest.substring(0, bar);
            String sel = rest.substring(bar + 1);
            Map<String, String> perClass = pinnedByDisplay.get(cls);
            if (perClass != null && perClass.remove(sel) != null) {
                conflictedSelectors.add(sel);
                String reason = "the same selector is used by injectors that need different members;"
                        + " one refmap entry cannot serve both";
                refused.add(cls + " selector \"" + sel + "\" -> " + reason + "; refused");
                record(configName, cls, sel, null, reason, false);
            }
        }
        if (!conflictedSelectors.isEmpty()) {
            for (Map<String, String> perClass : mappings.values()) {
                perClass.keySet().removeAll(conflictedSelectors);
            }
            applied.removeIf(line -> conflictedSelectors.stream()
                    .anyMatch(sel -> line.contains("selector \"" + sel + "\"")));
            boolean anyPin = false;
            for (Map<String, String> perClass : mappings.values()) {
                anyPin |= !perClass.isEmpty();
            }
            if (!anyPin) {
                Trace.warn("mixin-repair: " + modId + " config " + configName + " -> every selector that"
                        + " could be pinned is ambiguous (one string, several replacement members);"
                        + " the config is left un-shadowed");
                return null;
            }
        }

        String refmapName = refmapResourceName(configName);
        byte[] existingRefmap = null;
        String declaredRefmap = Json.optString(config, "refmap");
        if (declaredRefmap != null && !declaredRefmap.isBlank()) {
            existingRefmap = jar.readFile(declaredRefmap);
            if (existingRefmap == null) {
                // The mod names a refmap that cannot be read. Replacing that name with ours would
                // silently drop whatever it mapped, so this config is left alone.
                Trace.warn("mixin-repair: " + modId + " config " + configName + " declares refmap '"
                        + declaredRefmap + "', which is not readable from " + source + "; refusing to"
                        + " shadow it");
                return null;
            }
        }
        byte[] refmapBytes = RefmapJson.render(existingRefmap, mappings);
        if (refmapBytes == null) {
            Trace.warn("mixin-repair: " + modId + " config " + configName + " declares refmap '"
                    + declaredRefmap + "', whose JSON could not be merged; refusing to replace it");
            return null;
        }

        String repairedText = JsonEdit.withRefmap(text, refmapName);
        verify(text, repairedText, refmapName, configName);

        for (Map.Entry<String, Map<String, String>> perClass : pinnedByDisplay.entrySet()) {
            for (Map.Entry<String, String> e : perClass.getValue().entrySet()) {
                REPAIRED.put(key(configName, perClass.getKey(), e.getKey()), e.getValue());
            }
        }

        Trace.info("mixin-repair: " + modId + " config " + configName + " -> shadowed in the overlay with"
                + " refmap " + refmapName + " (" + applied.size() + " selector(s) pinned)");
        for (String line : applied) {
            Trace.info("    REPAIRED " + line);
        }
        for (String line : refused) {
            Trace.warn("    NOT REPAIRED " + line);
        }
        return new Entry(configName, repairedText.getBytes(StandardCharsets.UTF_8), refmapName,
                refmapBytes, applied, refused);
    }

    // ------------------------------------------------------------------
    // One mixin class
    // ------------------------------------------------------------------

    private static void repairMixinClass(JarContents jar, String pkg, String configName, String displayName,
            GameClassSources.Source game, Map<String, Map<String, String>> mappings,
            Map<String, Map<String, String>> pinnedByDisplay, List<String> applied, List<String> refused)
            throws IOException {
        String entry = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + displayName.replace('.', '/') + ".class";
        byte[] bytes = jar.readFile(entry);
        if (bytes == null) {
            refused.add(displayName + ": " + entry + " is not in the jar");
            return;
        }
        ClassNode mixinClass = new ClassNode();
        new ClassReader(bytes).accept(mixinClass, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        List<String> targets = mixinTargets(mixinClass);
        if (targets.isEmpty()) {
            return;
        }
        Set<String> atTargets = new java.util.HashSet<>();
        Map<AnnotationNode, MethodNode> injectors = new LinkedHashMap<>();
        for (MethodNode m : mixinClass.methods) {
            List<AnnotationNode> anns = new ArrayList<>();
            if (m.visibleAnnotations != null) {
                anns.addAll(m.visibleAnnotations);
            }
            if (m.invisibleAnnotations != null) {
                anns.addAll(m.invisibleAnnotations);
            }
            for (AnnotationNode a : anns) {
                String kind = MixinLayoutIndex.injectorKind(a.desc);
                if (kind == null) {
                    continue;
                }
                injectors.put(a, m);
                for (AnnotationNode at : MixinLayoutIndex.annotationList(MixinLayoutIndex.annotationValue(a, "at"))) {
                    String target = MixinLayoutIndex.atSpec(at) == null ? null : MixinLayoutIndex.atSpec(at).target();
                    if (target != null) {
                        atTargets.add(target.replaceAll("\\s", ""));
                    }
                }
            }
        }
        if (injectors.isEmpty()) {
            return;
        }

        for (String targetName : targets) {
            ClassNode target = GameClassNodes.read(game, targetName);
            if (target == null) {
                refused.add(displayName + ": target class " + targetName + " is not in the game's class files");
                continue;
            }
            for (Map.Entry<AnnotationNode, MethodNode> injectorEntry : injectors.entrySet()) {
                AnnotationNode injector = injectorEntry.getKey();
                MethodNode handler = injectorEntry.getValue();
                String kind = MixinLayoutIndex.injectorKind(injector.desc);
                List<String> selectors = MixinLayoutIndex.stringList(MixinLayoutIndex.annotationValue(injector, "method"));
                if (selectors.isEmpty()) {
                    selectors = MixinLayoutIndex.stringList(MixinLayoutIndex.annotationValue(injector, "target"));
                }
                if (selectors.isEmpty()) {
                    continue;
                }
                MixinLayoutIndex.Candidate candidate = candidateOf(kind, injector, selectors, targetName, handler);
                for (String selector : selectors) {
                    decide(configName, mixinClass.name, target, targetName, displayName, selector, candidate,
                            injector, handler, atTargets, mappings, pinnedByDisplay, applied, refused);
                }
            }
        }
    }

    /**
     * The rule, per selector. Nothing here is conditional on a mod, a class or a member name.
     *
     * @param mixinRef the MIXIN class's internal name: the key Mixin's refmap is looked up by, since
     *                 {@code AnnotatedMethodInfo.remap} passes {@code context.getClassRef()}, which is
     *                 {@code MixinInfo.classRef == ClassInfo.name}, described in Mixin's own javadoc as
     *                 "the ref (internal name) of the mixin class". A mapping filed under the target
     *                 class would never be looked up, and the miss is silent.
     */
    private static void decide(String configName, String mixinRef, ClassNode target, String targetName,
            String mixinDisplay, String selector, MixinLayoutIndex.Candidate candidate, AnnotationNode injector,
            MethodNode handler, Set<String> atTargets, Map<String, Map<String, String>> mappings,
            Map<String, Map<String, String>> pinnedByDisplay, List<String> applied, List<String> refused) {
        if (candidate.constant() != null) {
            // A core @ModifyConstant's injection point is a constant VALUE, not an @At member
            // reference, so the overload/@At rules below cannot decide it: deadMemberSatisfiesAllAts
            // is false for an empty @At list and every branch would report a bogus "would not satisfy
            // every @At" refusal. The constant arithmetic in MixinLayoutAnalysis owns this hook, and
            // MixinHookDisable acts on its NO_TARGET. Returning here is the same one-decision rule,
            // not a fifth opinion.
            return;
        }
        MixinLayoutAnalysis.OverloadChoice choice = MixinLayoutAnalysis.overloadChoice(target, selector);
        String injectorKind = MixinLayoutIndex.injectorKind(injector.desc);
        boolean captureLocals = localsCaptureRequested(injector);
        if (choice == null) {
            // RENAMED-SELECTOR: the compiler can still bind nothing under that name, but the injector's
            // own @At can say where the method went. NeoForge 26.2 split several vanilla methods into
            // new ones (Hud.extractHotbarAndDecorations -> extractHotbar / extractExperienceLevel /
            // extractContextualInfoBarBackground); the call edge the injector names is still present,
            // inside exactly one member of the same class. A refmap pin of the old name to that member
            // is the same mechanism used for the overload pin, and it is provable from the annotation.
            repointRenamedSelector(configName, mixinRef, target, targetName, mixinDisplay, selector, candidate,
                    injector, handler, captureLocals, mappings, pinnedByDisplay, applied, refused);
            return; // a pinned descriptor, a wildcard, or fewer than two members: nothing else owed
        }

        if (!choice.decidable()) {
            // ANCHOR-UNIQUE: the choice of "which overload is live" cannot be made from callers, but it
            // does not have to be. The injector's own @At can identify the member it was written for:
            // if exactly one overload satisfies every @At and Mixin does not target it, pinning to that
            // overload is provable from the annotation alone. Measured 2026-11-08 on meowdding-lib's
            // TextRenderablesMixin: bare-name "renderType" binds two members, Mixin takes the
            // two-argument one (no @At there, so the required callback fails and the launch dies), and
            // the one-argument overload is the only one containing the @At.
            MethodNode anchor = uniqueAtSatisfying(choice.overloads(), candidate);
            boolean pickedSatisfied = MixinLayoutAnalysis.deadMemberSatisfiesAllAts(choice.mixinPicks(), candidate);
            boolean kindAllowed = "WrapOperation".equals(injectorKind) || broad();

            if (anchor != null && !anchor.desc.equals(choice.mixinPicks().desc) && !pickedSatisfied
                    && kindAllowed) {
                String branch = "ANCHOR-UNIQUE";
                if (selector.indexOf('(') >= 0) {
                    return; // already descriptor-pinned; the rule only rewrites bare names
                }
                String key = selector.replaceAll("\\s", "");
                if (atTargets.contains(key)) {
                    refuse(configName, selector, mixinDisplay, targetName,
                            "the same string is also an @At target in this mixin class, and Mixin's refmap"
                                    + " cannot distinguish the two", refused, false);
                    return;
                }
                String pinned = anchor.name + anchor.desc;
                if (!handlerFits(injectorKind, candidate, handler, anchor, captureLocals)) {
                    refuse(configName, selector, mixinDisplay, targetName,
                            "handler " + handler.name + handler.desc + " does not fit " + pinned
                                    + ", which is the only @At-satisfying overload; Mixin would reject it"
                                    + " as 'Invalid descriptor'", refused, false);
                    return;
                }
                if (!recordPin(configName, mixinDisplay, selector, pinned)) {
                    refuse(configName, selector, mixinDisplay, targetName,
                            "the same selector is used by injectors that need different members (this one"
                                    + " needs " + pinned + "); one refmap entry cannot serve both, so no"
                                    + " pin is safe", refused, false);
                    return;
                }
                mappings.computeIfAbsent(mixinRef, k -> new LinkedHashMap<>()).put(key, pinned);
                pinnedByDisplay.computeIfAbsent(mixinDisplay, k -> new LinkedHashMap<>()).put(selector, pinned);
                record(configName, mixinDisplay, selector, pinned, null, false);
                applied.add(targetName + " selector \"" + selector + "\" [" + branch + "] is not the"
                        + " member Mixin targets (" + choice.mixinPicks().name + choice.mixinPicks().desc
                        + "); the only member satisfying every @At is " + pinned + " -> pinned to it");
                return;
            }

            refuse(configName, selector, mixinDisplay, targetName,
                    anchor == null
                            ? "no single overload satisfies every @At"
                            : "the only @At-satisfying overload is " + anchor.name + anchor.desc
                                    + ", but this branch only pins @WrapOperation by default (found @"
                                    + injectorKind + "); pass -D" + PROP + "=true to allow it",
                    refused, false);
            return;
        }

        MethodNode picked = choice.mixinPicks();
        MethodNode live = choice.live().get(0);
        if (picked.desc.equals(live.desc)) {
            return; // Mixin already picks the called member
        }
        boolean pickedSatisfied = MixinLayoutAnalysis.deadMemberSatisfiesAllAts(picked, candidate);
        boolean liveSatisfied = MixinLayoutAnalysis.deadMemberSatisfiesAllAts(live, candidate);
        if (!liveSatisfied) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "pinning " + (live.name + live.desc) + " would not satisfy every @At, so it would"
                            + " convert a silent hook into a Mixin InjectionError", refused, false);
            return;
        }
        if (selector.indexOf('(') >= 0) {
            return; // already descriptor-pinned; the rule only rewrites bare names
        }
        String key = selector.replaceAll("\\s", "");
        if (atTargets.contains(key)) {
            // Mixin remaps @At targets through the same refmapper (SelectorAnnotationContext.remap ->
            // AnnotatedMethodInfo.remap), so one string cannot be a selector and an @At target at once.
            refuse(configName, selector, mixinDisplay, targetName,
                    "the same string is also an @At target in this mixin class, and Mixin's refmap"
                            + " cannot distinguish the two", refused, false);
            return;
        }

        String branch;
        if (!pickedSatisfied) {
            // ALREADY-FAILING: Mixin's own required-callback count already fails on the member it
            // picked, so no working hook exists to move -- this branch can only turn a failure or a
            // silent no-op into an injection. Measured 2026-11-08 the branch was unsafe because it
            // pinned sodium-extra's handler to an overload its descriptor does not match; the
            // handlerFits gate below is exactly that check and now runs for every branch. The corpus
            // re-measured on 2026-11-22 (SkyBlock Enhanced, 66 mods) is the validation this branch was
            // waiting for, so it is no longer opt-in; -Dforbric.bootstrap.mixinRepair=off still
            // disables the whole repair pass.
            branch = "ALREADY-FAILING";
        } else {
            // DEAD-TODAY: Mixin is silent on the picked member, so the question is whether that member is
            // ever executed at all. The intra-class test alone cannot answer it -- measured on this pack,
            // 5 of 26 such picks are invoked from another class, and disabling those would kill live
            // hooks. The whole-jar index answers it; a non-empty answer means the hook is LIVE and
            // neither a pin (which would move it) nor a disable is honest.
            GameInvocationIndex index = GameInvocationIndex.shared();
            if (index == null) {
                refuse(configName, selector, mixinDisplay, targetName,
                        "Mixin is silent on the picked member (" + (picked.name + picked.desc)
                                + ") and the whole-jar index is unavailable ("
                                + GameInvocationIndex.resolutionNote() + "), so its deadness cannot be"
                                + " proved", refused, false);
                return;
            }
            Set<String> callers = index.callers(picked.name, picked.desc);
            if (!callers.isEmpty()) {
                refuse(configName, selector, mixinDisplay, targetName,
                        "Mixin picks " + (picked.name + picked.desc) + ", which is invoked by "
                                + GameInvocationIndex.describe(callers)
                                + " -- the hook is LIVE, not dead; it must be neither pinned nor disabled",
                        refused, true);
                return;
            }
            branch = "DEAD-TODAY";
        }

        if (!handlerFits(injectorKind, candidate, handler, live, captureLocals)) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "handler " + handler.name + handler.desc + " does not fit " + (live.name + live.desc)
                            + ", the member it would be pinned to; Mixin would reject it as"
                            + " 'Invalid descriptor'", refused, false);
            return;
        }
        if (!recordPin(configName, mixinDisplay, selector, choice.repairSelector())) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "the same selector is used by injectors that need different members (this one needs "
                            + choice.repairSelector() + "); one refmap entry cannot serve both, so no pin"
                            + " is safe", refused, false);
            return;
        }
        mappings.computeIfAbsent(mixinRef, k -> new LinkedHashMap<>()).put(key, choice.repairSelector());
        pinnedByDisplay.computeIfAbsent(mixinDisplay, k -> new LinkedHashMap<>())
                .put(selector, choice.repairSelector());
        record(configName, mixinDisplay, selector, choice.repairSelector(), null, false);
        applied.add(targetName + " selector \"" + selector + "\" [" + branch + "] picks "
                + picked.name + picked.desc + " -> pinned to " + choice.repairSelector()
                + " (annotation @" + injector.desc.substring(injector.desc.lastIndexOf('/') + 1,
                        injector.desc.length() - 1) + ")");
    }

    /**
     * The selector names a member that no longer exists on the host, but the injector's own
     * {@code @At} call edge does: NeoForge 26.2 renamed/split the vanilla member. Repoint the old name
     * at the one member that still contains that call edge.
     *
     * <p>Every guard below is a fact read from the annotation, the target class or the handler's own
     * descriptor. The repair is refused (with that fact recorded) whenever it cannot be proved, so a
     * rename never turns silence into a Mixin {@code InjectionError}.
     */
    private static void repointRenamedSelector(String configName, String mixinRef, ClassNode target,
            String targetName, String mixinDisplay, String selector, MixinLayoutIndex.Candidate candidate,
            AnnotationNode injector, MethodNode handler, boolean captureLocals,
            Map<String, Map<String, String>> mappings, Map<String, Map<String, String>> pinnedByDisplay,
            List<String> applied, List<String> refused) {
        // Only a single plain method name can be a renamed selector. A descriptor-pinned selector, a
        // regex, a wildcard or a MixinExtras sentinel is never treated as a rename.
        if (candidate.selectors().size() != 1 || selector.indexOf('(') >= 0 || selector.startsWith("@")
                || selector.startsWith("/") || selector.startsWith("L") || selector.indexOf('*') >= 0) {
            return;
        }
        // The name must bind nothing at all. If it binds an overload the overload rule owns it.
        if (!MixinLayoutAnalysis.selectors(target, selector).isEmpty()) {
            return;
        }
        // A rename is located ONLY by a resolvable @At: a positional anchor (HEAD/RETURN/TAIL) cannot
        // say which member replaced the old one, so it is left out of this rule.
        boolean targeted = !candidate.ats().isEmpty();
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            String kind = at == null ? null : at.kind();
            if (at == null || at.target() == null
                    || !("INVOKE".equals(kind) || "FIELD".equals(kind))) {
                targeted = false;
                break;
            }
        }
        if (!targeted) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "the selector name resolves to no member and its @At is positional, so the member"
                            + " it moved to cannot be located from bytecode", refused, false);
            return;
        }
        // Exactly one non-synthetic member of the target class must contain every @At. A synthetic
        // lambda body is not the renamed method (it is a fragment of one), and two candidates are an
        // ambiguity this rule must never guess through.
        List<MethodNode> holders = new ArrayList<>();
        for (MethodNode m : target.methods) {
            if ((m.access & org.objectweb.asm.Opcodes.ACC_SYNTHETIC) != 0 || m.name.startsWith("<")
                    || m.name.equals(selector)) {
                continue;
            }
            if (MixinLayoutAnalysis.deadMemberSatisfiesAllAts(m, candidate)) {
                holders.add(m);
            }
        }
        if (holders.isEmpty()) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "the selector name resolves to no member of " + targetName.replace('/', '.')
                            + " and no member of that class contains this injector's @At, so the"
                            + " renamed member cannot be identified", refused, false);
            return;
        }
        if (holders.size() > 1) {
            List<String> names = new ArrayList<>();
            for (MethodNode m : holders) {
                names.add(m.name + m.desc);
            }
            refuse(configName, selector, mixinDisplay, targetName,
                    "the selector name resolves to no member of " + targetName.replace('/', '.')
                            + " and this injector's @At occurs in " + holders.size() + " members ("
                            + String.join(", ", names) + "); a rename target would be a guess", refused, false);
            return;
        }
        MethodNode renamed = holders.get(0);
        String injectorKind = MixinLayoutIndex.injectorKind(injector.desc);
        if (!handlerFits(injectorKind, candidate, handler, renamed, captureLocals)) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "the selector name resolves to no member of " + targetName.replace('/', '.')
                            + "; the only member containing this injector's @At is "
                            + renamed.name + renamed.desc + ", but handler " + handler.name + handler.desc
                            + " does not fit it, so Mixin would reject the pin as 'Invalid descriptor'",
                    refused, false);
            return;
        }
        String pinned = renamed.name + renamed.desc;
        if (!recordPin(configName, mixinDisplay, selector, pinned)) {
            refuse(configName, selector, mixinDisplay, targetName,
                    "the same selector is used by injectors that need different members (this one needs "
                            + pinned + "); one refmap entry cannot serve both, so no pin is safe",
                    refused, false);
            return;
        }
        mappings.computeIfAbsent(mixinRef, k -> new LinkedHashMap<>()).put(selector.replaceAll("\\s", ""), pinned);
        pinnedByDisplay.computeIfAbsent(mixinDisplay, k -> new LinkedHashMap<>()).put(selector, pinned);
        record(configName, mixinDisplay, selector, pinned, null, false);
        applied.add(targetName + " selector \"" + selector + "\" [RENAMED-TARGET] resolves to no member of "
                + targetName.replace('/', '.') + "; the only member containing this injector's @At is "
                + pinned + " -> pinned to it");
    }

    /** Records one refusal in both the human log and the machine-readable decision table. */
    private static void refuse(String configName, String selector, String mixinDisplay, String targetName,
            String reason, List<String> refused, boolean hookLive) {
        String k = configName + "|" + mixinDisplay + "|" + selector;
        REFUSED_KEYS.add(k);
        if (PIN_BY_KEY.containsKey(k)) {
            CONFLICTED.add(k);
        }
        refused.add(mixinDisplay + " selector \"" + selector + "\" -> " + targetName + ": " + reason
                + "; refused");
        record(configName, mixinDisplay, selector, null, reason, hookLive);
    }

    /**
     * Whether the injector asks Mixin to capture locals ({@code @Inject.locals} other than
     * {@code NO_CAPTURE}/{@code PRINT}). Mixin's "simple" callback descriptor -- a handler taking only
     * the CallbackInfo -- is accepted only when local capture is not requested.
     */
    private static boolean localsCaptureRequested(AnnotationNode injector) {
        Object value = MixinLayoutIndex.annotationValue(injector, "locals");
        if (value instanceof String[] enumValue && enumValue.length >= 2) {
            return !("NO_CAPTURE".equals(enumValue[1]) || "PRINT".equals(enumValue[1]));
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /** The single overload that satisfies every @At, or {@code null} when zero or several do. */
    private static MethodNode uniqueAtSatisfying(List<MethodNode> overloads,
            MixinLayoutIndex.Candidate candidate) {
        MethodNode found = null;

        for (MethodNode m : overloads) {
            if (!MixinLayoutAnalysis.deadMemberSatisfiesAllAts(m, candidate)) {
                continue;
            }
            if (found != null) {
                return null;
            }
            found = m;
        }

        return found;
    }
    /** Operation<...> from MixinExtras; the last parameter of every @WrapOperation handler. */
    private static final String OPERATION =
            "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    private static final String CALLBACK_INFO =
            "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CALLBACK_INFO_RETURNABLE =
            "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";

    /**
     * Whether the annotated handler's own descriptor can accept the member it would be pinned to.
     *
     * <p>Measured 2026-11-08: without this check the {@code DEAD-TODAY} branch pinned sodium-extra's
     * {@code addBreakingBlockEffect} selector to an overload whose argument list the handler does not
     * match, and Mixin aborted the transform with
     * {@code InvalidInjectionException: Invalid descriptor on ... @Inject}. The pin was provable from
     * the @At, but the handler was not shaped for that member; only Mixin's own callback check knows
     * that, so the shape has to be checked here before the pin is offered.
     *
     * <p>Only the two shapes this class actually pins are modelled; any other injector kind is
     * refused, which is the safe direction (no pin, the diagnosis reports the injector as before).
     */
    static boolean handlerFits(String kind, MixinLayoutIndex.Candidate candidate, MethodNode handler,
            MethodNode target, boolean captureLocals) {
        return handler != null && baseFits(kind, candidate, handler.desc, target, captureLocals);
    }

    /**
     * The same test, on a descriptor the caller has already reduced to the injector's <b>base</b>
     * parameters. MixinExtras "sugar" parameters ({@code @Local}, {@code @Share}, {@code @This}) are
     * appended to the base descriptor by MixinExtras itself, so the shape Mixin checks is
     * <em>base</em>, not the handler's full parameter list. A caller that has stripped the
     * sugar-annotated tail calls this to ask the same question about the remaining parameters.
     */
    static boolean baseFits(String kind, MixinLayoutIndex.Candidate candidate, String handlerDescriptor,
            MethodNode target, boolean captureLocals) {
        if (kind == null || handlerDescriptor == null || target == null || target.name.startsWith("<")) {
            return false;
        }
        List<String> actual = argDescriptors(handlerDescriptor);

        if ("Inject".equals(kind)) {
            String callbackInfo = Type.getReturnType(target.desc).equals(Type.VOID_TYPE)
                    ? CALLBACK_INFO
                    : CALLBACK_INFO_RETURNABLE;
            List<String> expected = argDescriptors(target.desc);
            if (actual.size() >= expected.size() + 1) {
                boolean full = true;
                for (int i = 0; i < expected.size(); i++) {
                    if (!expected.get(i).equals(actual.get(i))) {
                        full = false;
                        break;
                    }
                }
                if (full && actual.get(expected.size()).equals(callbackInfo)) {
                    return true;
                }
            }
            // Mixin's "simple" callback descriptor: the handler takes ONLY the CallbackInfo(Returnable)
            // and no target arguments. CallbackInjector.checkDescriptor accepts it through
            // Target.getSimpleCallbackDescriptor() -- but only when local capture is not in play
            // (`&& !this.canCaptureLocals`), so a request to capture locals refuses it here too.
            return !captureLocals && actual.size() == 1 && actual.get(0).equals(callbackInfo);
        }

        if ("WrapOperation".equals(kind) || "WrapWithCondition".equals(kind)) {
            return wrapOperationFits(kind, candidate, handlerDescriptor, actual, target);
        }

        if ("ModifyExpressionValue".equals(kind)) {
            return expressionValueFits(candidate, handlerDescriptor, actual, target);
        }

        if ("ModifyArg".equals(kind)) {
            return modifyArgFits(candidate, handlerDescriptor, actual, target);
        }

        if ("ModifyArgs".equals(kind)) {
            return modifyArgsFits(handlerDescriptor, actual, target);
        }

        if ("ModifyVariable".equals(kind)) {
            return modifyVariableFits(handlerDescriptor, actual, target);
        }

        if ("Redirect".equals(kind)) {
            return redirectFits(candidate, handlerDescriptor, actual, target);
        }

        if ("ModifyReturnValue".equals(kind)) {
            return returnValueFits(handlerDescriptor, actual, target);
        }

        if ("WrapMethod".equals(kind)) {
            return wrapMethodFits(handlerDescriptor, actual, target);
        }

        return false;
    }

    // ------------------------------------------------------------------
    // Kind-specific handler shapes, derived from Mixin / MixinExtras' own validators
    // ------------------------------------------------------------------

    /**
     * The instruction a candidate's {@code @At} selects in the holder, read from the holder's bytecode
     * (owner, name, descriptor and opcode). {@code null} when the {@code @At} is positional, names no
     * instruction, or matches instructions with different descriptors (then no single shape can be
     * proved).
     */
    private record CallRef(String owner, String name, String desc, int opcode) {
        boolean isStatic() {
            return opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
        }

        boolean isField() {
            return opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC
                    || opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC;
        }

        boolean isSetter() {
            return opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC;
        }
    }

    private record AtTarget(String owner, String name, String desc) {}

    private static CallRef selectedCall(MixinLayoutIndex.Candidate candidate, MethodNode holder) {
        if (candidate == null || holder == null || holder.instructions == null) {
            return null;
        }
        CallRef found = null;
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || at.target() == null) {
                return null;
            }
            boolean invoke = "INVOKE".equals(at.kind());
            boolean field = "FIELD".equals(at.kind());
            if (!invoke && !field) {
                return null;
            }
            AtTarget t = atTarget(at.target());
            if (t == null) {
                return null;
            }
            List<AbstractInsnNode> matches = new ArrayList<>();
            for (AbstractInsnNode insn : holder.instructions) {
                if (invoke && insn instanceof MethodInsnNode call && call.owner.equals(t.owner())
                        && call.name.equals(t.name())) {
                    matches.add(call);
                } else if (field && insn instanceof FieldInsnNode f && f.owner.equals(t.owner())
                        && f.name.equals(t.name())) {
                    matches.add(f);
                }
            }
            if (matches.isEmpty()) {
                return null;
            }
            String desc = null;
            int opcode = -1;
            for (AbstractInsnNode insn : matches) {
                String d = insn instanceof MethodInsnNode call ? call.desc : ((FieldInsnNode) insn).desc;
                int o = insn.getOpcode();
                if (desc == null) {
                    desc = d;
                    opcode = o;
                } else if (!desc.equals(d)) {
                    return null; // one @At cannot select instructions with different descriptors
                } else if (!sameKind(o, opcode)) {
                    return null;
                }
            }
            CallRef ref = new CallRef(t.owner(), t.name(), desc, opcode);
            if (found != null && !found.equals(ref)) {
                return null;
            }
            found = ref;
        }
        return found;
    }

    /** Static-ness is what the handler shape depends on; a GET/PUT pair of the same field is the same. */
    private static boolean sameKind(int a, int b) {
        return isStaticOpcode(a) == isStaticOpcode(b);
    }

    private static boolean isStaticOpcode(int opcode) {
        return opcode == Opcodes.INVOKESTATIC || opcode == Opcodes.GETSTATIC || opcode == Opcodes.PUTSTATIC;
    }

    private static AtTarget atTarget(String target) {
        if (target == null || !target.startsWith("L") || target.indexOf(';') < 0) {
            return null;
        }
        String t = target.replaceAll("\\s", "");
        int semi = t.indexOf(';');
        int open = t.indexOf('(', semi + 1);
        if (open >= 0) {
            return new AtTarget(t.substring(1, semi), t.substring(semi + 1, open), t.substring(open));
        }
        int colon = t.indexOf(':', semi + 1);
        if (colon < 0) {
            return new AtTarget(t.substring(1, semi), t.substring(semi + 1), "");
        }
        return new AtTarget(t.substring(1, semi), t.substring(semi + 1, colon), t.substring(colon + 1));
    }

    private static boolean prefixOf(List<String> extra, List<String> targetArgs) {
        if (extra.size() > targetArgs.size()) {
            return false;
        }
        for (int i = 0; i < extra.size(); i++) {
            if (!extra.get(i).equals(targetArgs.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** The values Mixin hands the handler before any target-method capture: receiver? + call values. */
    private static List<String> callParams(CallRef call) {
        List<String> out = new ArrayList<>();
        if (!call.isStatic()) {
            out.add("L" + call.owner() + ";");
        }
        if (call.isField()) {
            if (call.isSetter()) {
                out.add(call.desc());
            }
        } else {
            out.addAll(argDescriptors(call.desc()));
        }
        return out;
    }

    /**
     * {@code @WrapOperation} / {@code @WrapWithCondition}: the handler receives the wrapped call's
     * receiver (when instance) and arguments, then {@code Operation} (for WrapOperation only); its
     * return type is the call's return type (or {@code boolean} for the condition form). MixinExtras'
     * {@code Injector.validateParams} then lets a trailing run capture a prefix of the target method's
     * own arguments.
     */
    private static boolean wrapOperationFits(String kind, MixinLayoutIndex.Candidate candidate,
            String handlerDescriptor, List<String> actual, MethodNode target) {
        CallRef call = selectedCall(candidate, target);
        if (call == null || call.isField() || call.isSetter()) {
            return false;
        }
        boolean condition = "WrapWithCondition".equals(kind);
        List<String> expected = callParams(call);
        if (condition) {
            if (!Type.getReturnType(handlerDescriptor).equals(Type.BOOLEAN_TYPE)) {
                return false;
            }
        } else {
            expected.add(OPERATION);
            if (!Type.getReturnType(handlerDescriptor).equals(Type.getReturnType(call.desc()))) {
                return false;
            }
        }
        if (actual.size() < expected.size()) {
            return false;
        }
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).equals(actual.get(i))) {
                return false;
            }
        }
        return prefixOf(actual.subList(expected.size(), actual.size()), argDescriptors(target.desc));
    }

    /**
     * {@code @ModifyExpressionValue}: the handler receives the expression's value and returns the
     * replacement; a trailing run captures a prefix of the target method's arguments
     * ({@code Injector.validateParams(data, valueType)} followed by the capture loop). It never receives
     * the wrapped call's receiver.
     */
    private static boolean expressionValueFits(MixinLayoutIndex.Candidate candidate,
            String handlerDescriptor, List<String> actual, MethodNode target) {
        CallRef call = selectedCall(candidate, target);
        if (call == null) {
            return false;
        }
        String value = call.isField() ? call.desc() : Type.getReturnType(call.desc()).getDescriptor();
        if (actual.isEmpty() || !actual.get(0).equals(value)) {
            return false;
        }
        if (!Type.getReturnType(handlerDescriptor).getDescriptor().equals(value)) {
            return false;
        }
        return prefixOf(actual.subList(1, actual.size()), argDescriptors(target.desc));
    }

    /** {@code @ModifyReturnValue}: value = the target method's return type; same capture rule as MEV. */
    private static boolean returnValueFits(String handlerDescriptor, List<String> actual, MethodNode target) {
        String value = Type.getReturnType(target.desc).getDescriptor();
        if (actual.isEmpty() || !actual.get(0).equals(value)) {
            return false;
        }
        if (!Type.getReturnType(handlerDescriptor).getDescriptor().equals(value)) {
            return false;
        }
        return prefixOf(actual.subList(1, actual.size()), argDescriptors(target.desc));
    }

    /**
     * {@code @ModifyArg}, from Mixin's {@code ModifyArgInjector}: {@code findArgIndex} requires the
     * annotation's {@code index} (or the unique argument inferred from the handler return type) to be in
     * range and its type to equal the handler's return type. Single-argument mode is the handler with
     * exactly one base parameter, which must be that same type; multi-argument mode requires the handler
     * parameters to equal the wrapped invocation's argument descriptors exactly.
     */
    private static boolean modifyArgFits(MixinLayoutIndex.Candidate candidate, String handlerDescriptor,
            List<String> actual, MethodNode target) {
        CallRef call = selectedCall(candidate, target);
        if (call == null || call.isField() || call.isSetter()) {
            return false;
        }
        List<String> callArgs = argDescriptors(call.desc());
        String ret = Type.getReturnType(handlerDescriptor).getDescriptor();
        int index = candidate == null ? -1 : candidate.modifyArgIndex();
        if (index < 0) {
            int found = -1;
            for (int i = 0; i < callArgs.size(); i++) {
                if (callArgs.get(i).equals(ret)) {
                    if (found >= 0) {
                        return false; // two arguments of the same type: the annotation gives no index
                    }
                    found = i;
                }
            }
            if (found < 0) {
                return false;
            }
            index = found;
        } else if (index >= callArgs.size()) {
            return false;
        }
        if (!callArgs.get(index).equals(ret)) {
            return false;
        }
        if (actual.size() == 1) {
            return actual.get(0).equals(ret);
        }
        return actual.equals(callArgs);
    }

    /** {@code @ModifyArgs}: {@code (Args)V} or {@code (Args, <target method's whole argument list>)V}. */
    private static boolean modifyArgsFits(String handlerDescriptor, List<String> actual, MethodNode target) {
        String argsType = "Lorg/spongepowered/asm/mixin/injection/invoke/arg/Args;";
        if (actual.isEmpty() || !actual.get(0).equals(argsType)
                || !Type.getReturnType(handlerDescriptor).equals(Type.VOID_TYPE)) {
            return false;
        }
        return actual.size() == 1 || actual.subList(1, actual.size()).equals(argDescriptors(target.desc));
    }

    /**
     * {@code @ModifyVariable}: {@code (T value, <target argument prefix>...)T}; the captured local's type
     * is the handler's first parameter, the return type must be the same type (never void) and the
     * validator then captures target arguments.
     */
    private static boolean modifyVariableFits(String handlerDescriptor, List<String> actual, MethodNode target) {
        if (actual.isEmpty()) {
            return false;
        }
        String type = actual.get(0);
        if (!Type.getReturnType(handlerDescriptor).getDescriptor().equals(type)) {
            return false;
        }
        return prefixOf(actual.subList(1, actual.size()), argDescriptors(target.desc));
    }

    /**
     * {@code @Redirect}: the handler replaces the instruction, so it receives the receiver (instance)
     * and the call's arguments (or the field's value for a setter) and returns the call/field type
     * (void for a setter). Like the other Mixin-core injectors it may then capture a prefix of the
     * target method's arguments.
     */
    private static boolean redirectFits(MixinLayoutIndex.Candidate candidate, String handlerDescriptor,
            List<String> actual, MethodNode target) {
        CallRef call = selectedCall(candidate, target);
        if (call == null) {
            return false;
        }
        if (call.isField()) {
            if (call.isSetter()) {
                if (!Type.getReturnType(handlerDescriptor).equals(Type.VOID_TYPE)) {
                    return false;
                }
            } else if (!Type.getReturnType(handlerDescriptor).getDescriptor().equals(call.desc())) {
                return false;
            }
        } else if (!Type.getReturnType(handlerDescriptor).equals(Type.getReturnType(call.desc()))) {
            return false;
        }
        List<String> expected = callParams(call);
        if (actual.size() < expected.size()) {
            return false;
        }
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).equals(actual.get(i))) {
                return false;
            }
        }
        return prefixOf(actual.subList(expected.size(), actual.size()), argDescriptors(target.desc));
    }

    /** {@code @WrapMethod}: the wrapper replaces the target, so it takes its arguments plus Operation. */
    private static boolean wrapMethodFits(String handlerDescriptor, List<String> actual, MethodNode target) {
        List<String> expected = argDescriptors(target.desc);
        expected.add(OPERATION);
        return actual.equals(expected)
                && Type.getReturnType(handlerDescriptor).equals(Type.getReturnType(target.desc));
    }

    private static String firstInvokeTarget(MixinLayoutIndex.Candidate candidate) {
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at != null && "INVOKE".equals(at.kind()) && at.target() != null) {
                return at.target().replaceAll("\\s", "");
            }
        }
        return null;
    }

    /** The first INVOKE or FIELD @At target: the value an injected MixinExtras handler sees. */
    private static String firstTarget(MixinLayoutIndex.Candidate candidate) {
        for (MixinLayoutIndex.AtSpec at : candidate.ats()) {
            if (at == null || at.target() == null) {
                continue;
            }
            if ("INVOKE".equals(at.kind()) || "FIELD".equals(at.kind())) {
                return at.target().replaceAll("\\s", "");
            }
        }
        return null;
    }

    private static List<String> argDescriptors(String methodDesc) {
        List<String> out = new ArrayList<>();
        for (Type type : Type.getArgumentTypes(methodDesc)) {
            out.add(type.getDescriptor());
        }
        return out;
    }
    private static MixinLayoutIndex.Candidate candidateOf(String kind, AnnotationNode injector,
            List<String> selectors, String targetName, MethodNode handler) {
        List<MixinLayoutIndex.AtSpec> ats = new ArrayList<>();
        for (AnnotationNode at : MixinLayoutIndex.annotationList(MixinLayoutIndex.annotationValue(injector, "at"))) {
            MixinLayoutIndex.AtSpec spec = MixinLayoutIndex.atSpec(at);
            if (spec != null) {
                ats.add(spec);
            }
        }
        List<MixinLayoutIndex.SliceSpec> slices = new ArrayList<>();
        for (AnnotationNode s : MixinLayoutIndex.annotationList(MixinLayoutIndex.annotationValue(injector, "slice"))) {
            slices.add(new MixinLayoutIndex.SliceSpec(
                    str(MixinLayoutIndex.annotationValue(s, "id")),
                    MixinLayoutIndex.atSpec(MixinLayoutIndex.annotationValue(s, "from")),
                    MixinLayoutIndex.atSpec(MixinLayoutIndex.annotationValue(s, "to"))));
        }
        Integer require = injector != null && MixinLayoutIndex.annotationValue(injector, "require") instanceof Integer i
                ? i : null;
        Integer argIndex = injector != null && MixinLayoutIndex.annotationValue(injector, "index") instanceof Integer i
                ? i : null;
        return new MixinLayoutIndex.Candidate("", "", "", "", kind == null ? "" : kind, "", "",
                List.copyOf(selectors), List.copyOf(ats), List.copyOf(slices),
                require == null ? 0 : require, false,
                MixinLayoutIndex.isConstantSelector(kind == null ? "" : kind),
                argIndex == null ? -1 : argIndex,
                MixinLayoutIndex.constantSpec(injector, kind == null ? "" : kind), false,
                handler == null ? List.of() : MixinLayoutIndex.localNameCaptures(handler));
    }

    private static List<String> mixinTargets(ClassNode mixinClass) {
        AnnotationNode mixin = null;
        for (List<AnnotationNode> list : List.of(
                mixinClass.visibleAnnotations == null ? List.<AnnotationNode>of() : mixinClass.visibleAnnotations,
                mixinClass.invisibleAnnotations == null ? List.<AnnotationNode>of() : mixinClass.invisibleAnnotations)) {
            for (AnnotationNode a : list) {
                if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(a.desc)) {
                    mixin = a;
                }
            }
        }
        List<String> targets = new ArrayList<>();
        if (mixin == null) {
            return targets;
        }
        Object value = MixinLayoutIndex.annotationValue(mixin, "value");
        List<Object> types = new ArrayList<>();
        if (value instanceof Type t) {
            types.add(t);
        } else if (value instanceof List<?> list) {
            types.addAll(list);
        }
        for (Object o : types) {
            if (o instanceof Type t) {
                targets.add(t.getClassName());
            }
        }
        for (String s : MixinLayoutIndex.stringList(MixinLayoutIndex.annotationValue(mixin, "targets"))) {
            targets.add(s.replace('/', '.'));
        }
        return targets;
    }

    private static void collect(List<String> out, Object value) {
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof String s) {
                    out.add(s);
                }
            }
        } else if (value instanceof String s) {
            out.add(s);
        }
    }

    private static String str(Object o) {
        return o instanceof String s ? s : null;
    }

    /** A resource name nothing else in the overlay can collide with. */
    static String refmapResourceName(String configName) {
        String base = configName.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        if (base.toLowerCase(Locale.ROOT).endsWith(".json")) {
            base = base.substring(0, base.length() - 5);
        }
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            safe.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_' ? c : '_');
        }
        return "forbric-overload-repair." + safe + ".refmap.json";
    }

    /** The edited config must still parse, and must differ from the original only in {@code refmap}. */
    private static void verify(String original, String edited, String refmapName, String configName) {
        Object before = Json.parse(original);
        Object after = Json.parse(edited);
        if (!(before instanceof Map<?, ?> b) || !(after instanceof Map<?, ?> a)) {
            throw new IllegalStateException("config " + configName + " is not a JSON object");
        }
        if (!refmapName.equals(a.get("refmap"))) {
            throw new IllegalStateException("config " + configName + " edit did not take effect");
        }
        for (Map.Entry<?, ?> e : b.entrySet()) {
            if ("refmap".equals(e.getKey())) {
                continue;
            }
            Object other = a.get(e.getKey());
            if (other == null ? e.getValue() != null : !other.equals(e.getValue())) {
                throw new IllegalStateException("config " + configName + " edit changed key '"
                        + e.getKey() + "': " + e.getValue() + " -> " + other);
            }
        }
        // The edit may add at most the one key it exists for.
        int expected = b.size() + (b.get("refmap") == null ? 1 : 0);
        if (a.size() != expected) {
            throw new IllegalStateException("config " + configName + " edit changed the key count: "
                    + b.size() + " -> " + a.size());
        }
        for (Object key : a.keySet()) {
            if (!b.containsKey(key) && !"refmap".equals(key)) {
                throw new IllegalStateException("config " + configName + " edit added key '" + key + "'");
            }
        }
    }
}
