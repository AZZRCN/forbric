package dev.forbric.platform.neoforge.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.ClassInfo;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

import java.util.List;
import java.util.Set;

/**
 * Restores the ORIGINAL shape of host classes that NeoForge patches changed, before any mod's mixin is applied.
 *
 * <h2>The problem this solves</h2>
 * A Fabric mod compiled against the vanilla client links against vanilla member shapes. NeoForge's patches change some
 * of them, and the mod then fails in a way that looks unrelated: measured 2026-11-21, polytone's
 * {@code @Accessor("providers")} reported "No candidates were found matching
 * providers:Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;" because NeoForge's patch replaces
 *
 * <pre>
 *   private final Int2ObjectMap&lt;ParticleProvider&lt;?&gt;&gt; providers
 * </pre>
 *
 * with
 *
 * <pre>
 *   private final Map&lt;Identifier, ParticleProvider&lt;?&gt;&gt; providers
 * </pre>
 *
 * - same name, different descriptor.
 *
 * <h2>Why a plugin rather than a normal mixin</h2>
 * A mixin cannot add a field that already exists under the same name, and {@code @Shadow} fails when the descriptor
 * differs. {@link IMixinConfigPlugin#preApply} runs before the mixins of that config are applied and hands us the
 * target {@link ClassNode}, so the rename can happen first; afterwards the vanilla-shaped field is a NEW member that
 * an accessor can resolve.
 *
 * <h2>Scope</h2>
 * Only shapes that a mod cannot work around are touched, and each one is added explicitly with the reason it exists.
 * This is a platform-level shape repair, not a per-mod special case: the trigger is the host class and the field
 * descriptor, never a mod id.
 */
public class CompatShapePlugin implements IMixinConfigPlugin {

    private static final String PARTICLE_RESOURCES = "net/minecraft/client/particle/ParticleResources";

    /** The shape vanilla declares and Fabric mods link against. */
    private static final String PROPERTIES_DESCRIPTOR =
            "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;";
    private static final String PROPERTIES_SIGNATURE =
            "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap<Lnet/minecraft/client/particle/ParticleProvider<*>;>;";

    /** What NeoForge's patch renamed it to internally, so both can coexist. */
    private static final String NEOFORGE_FIELD = "neoforgeProviders";
    private static final String VANILLA_FIELD = "providers";

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        repairParticleResources(targetClassName, targetClass);

        if (FOG_RENDERER.equals(targetClass.name) && Boolean.getBoolean("forbric.compat.fogLocal")) {
            collapseFogLocal(targetClass);
        }

        if (SCREEN_EFFECT.equals(targetClass.name) && Boolean.getBoolean("forbric.compat.screenEffect")) {
            restoreScreenEffectBlockState(targetClass);
        }


    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    private void repairParticleResources(String targetClassName, ClassNode targetClass) {
        if (!PARTICLE_RESOURCES.equals(targetClass.name)) {
            return;
        }

        if (targetClass.fields == null || targetClass.fields.isEmpty()) {
            return;
        }

        boolean renamed = false;
        boolean vanillaShapePresent = false;

        for (FieldNode field : targetClass.fields) {
            if (!VANILLA_FIELD.equals(field.name)) {
                continue;
            }

            if (PROPERTIES_DESCRIPTOR.equals(field.desc)) {
                vanillaShapePresent = true;
                continue;
            }

            field.name = NEOFORGE_FIELD;
            renamed = true;
        }

        if (!renamed) {
            // Already repaired by an earlier pass (the plugin runs once per mixin in this config).
            return;
        }

        // Every in-class reference has to follow the rename, or the field is written under one name and read under
        // another.
        if (targetClass.methods != null) {
            for (MethodNode method : targetClass.methods) {
                if (method.instructions == null) {
                    continue;
                }

                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof FieldInsnNode access
                            && PARTICLE_RESOURCES.equals(access.owner)
                            && VANILLA_FIELD.equals(access.name)) {
                        access.name = NEOFORGE_FIELD;
                    }
                }
            }
        }

        if (!vanillaShapePresent) {
            // Non-final on purpose: the vanilla field is filled by the compatibility layer, and a final field with no
            // assignment in <init> is legal but invites a verifier argument for no benefit.
            FieldNode restored = new FieldNode(
                    org.objectweb.asm.Opcodes.ACC_PRIVATE,
                    VANILLA_FIELD,
                    PROPERTIES_DESCRIPTOR,
                    PROPERTIES_SIGNATURE,
                    null);
            targetClass.fields.add(restored);
        }

        System.out.println("[Forbric] compat-shape: " + PARTICLE_RESOURCES
                + " providers -> " + NEOFORGE_FIELD + " and the vanilla "
                + PROPERTIES_DESCRIPTOR + " shape restored");
    }
    // ---------------------------------------------------------------------------------------------------------
    // FogRenderer: collapse two same-typed locals into one
    // ---------------------------------------------------------------------------------------------------------

    private static final String FOG_RENDERER = "net/minecraft/client/renderer/fog/FogRenderer";
    private static final String FOG_ENVIRONMENT = "Lnet/minecraft/client/renderer/fog/environment/FogEnvironment;";
    private static final String CHOSEN_FIELD = "forbricChosenFogEnvironment";

    /**
     * NeoForge's patch adds {@code FogEnvironment chosenEnvironment} to {@code setupFog}, next to the loop variable of
     * the same type. A mod asking MixinExtras for {@code @Local FogEnvironment} then has TWO candidates and the sugar
     * fails to validate - measured 2026-11-21 on puzzleslib (crash before the world loads).
     *
     * <p>Moving the added local into a static field leaves exactly one local of that type, so the type-only capture is
     * unambiguous again. The static field is safe here: {@code setupFog} is a single-threaded render path.
     */
    private void repairFogRenderer(ClassNode targetClass) {
        if (targetClass.fields == null || targetClass.methods == null) {
            return;
        }

        boolean fieldPresent = false;

        for (FieldNode field : targetClass.fields) {
            if (CHOSEN_FIELD.equals(field.name)) {
                fieldPresent = true;
            }
        }

        if (!fieldPresent) {
            targetClass.fields.add(new FieldNode(org.objectweb.asm.Opcodes.ACC_PRIVATE
                    | org.objectweb.asm.Opcodes.ACC_STATIC, CHOSEN_FIELD, FOG_ENVIRONMENT, null, null));
        }

        int removed = 0;

        for (MethodNode method : targetClass.methods) {
            if (!"setupFog".equals(method.name)) {
                continue;
            }

            if (Boolean.getBoolean("forbric.diagnose.fogLocals")) {
                System.out.println("[Forbric] diagnose fogLocals method=" + method.name + method.desc
                        + " locals=" + (method.localVariables == null ? "null" : String.valueOf(method.localVariables.size())));
            }

            if (method.localVariables == null) {
                continue;
            }

            java.util.List<org.objectweb.asm.tree.LocalVariableNode> fogLocals = new java.util.ArrayList<>();

            for (var local : method.localVariables) {
                if (FOG_ENVIRONMENT.equals(local.desc)) {
                    fogLocals.add(local);
                }
            }

            if (fogLocals.size() < 2) {
                continue;
            }

            // ONLY the debug-table entry is dropped. The bytecode keeps writing and reading that slot exactly as
            // before, so behaviour is untouched - the earlier version replaced the accesses with a static field and
            // that broke two unrelated native modules' guards in acceptance (measured 2026-11-22). MixinExtras
            // resolves @Local against the LocalVariableTable, so removing the entry is enough to make the capture
            // unambiguous, and a local without an LVT entry still works at runtime.
            for (var local : fogLocals) {
                boolean chosen = local.name != null && local.name.toLowerCase(java.util.Locale.ROOT).contains("chosen");

                if (!chosen) {
                    continue;
                }

                method.localVariables.remove(local);
                removed++;
            }
        }

        int moved = removed;
        if (moved > 0) {
            System.out.println("[Forbric] compat-shape: " + FOG_RENDERER + " setupFog dropped " + moved
                    + " debug-table entry(ies) for the added FogEnvironment local, so @Local FogEnvironment has one"
                    + " candidate; bytecode untouched");
        }
    }
    /**
     * Collapses NeoForge's added {@code chosenEnvironment} local into the loop variable's slot, so that exactly one
     * {@code FogEnvironment} local remains and a mod's {@code @Local FogEnvironment} has a single candidate.
     *
     * <p>Unlike the earlier attempt (which MOVED the writes into a static field), this keeps the code writing to a
     * local: the two slots are merged into the loop variable's slot, so behaviour is unchanged and no field is
     * involved. Frames are recomputed by Mixin's writer after this pass, which is why editing locals here is safe.
     *
     * <p>Gated off by default: it changes a class on the client's earliest load path, and the engine that proved it
     * needed this (puzzleslib) is not part of the acceptance suite.
     */
    private void collapseFogLocal(ClassNode targetClass) {
        if (targetClass.methods == null) {
            return;
        }

        for (MethodNode method : targetClass.methods) {
            if (!"setupFog".equals(method.name) || method.localVariables == null) {
                continue;
            }

            int loopSlot = -1;
            int chosenSlot = -1;

            for (var local : method.localVariables) {
                if (!FOG_ENVIRONMENT.equals(local.desc)) {
                    continue;
                }

                if (local.name != null && local.name.toLowerCase(java.util.Locale.ROOT).contains("chosen")) {
                    chosenSlot = local.index;
                } else {
                    loopSlot = local.index;
                }
            }

            if (loopSlot < 0 || chosenSlot < 0) {
                continue;
            }

            int rewritten = 0;
            final int chosen = chosenSlot;

            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof org.objectweb.asm.tree.VarInsnNode var && var.var == chosenSlot) {
                    var.var = loopSlot;
                    rewritten++;
                }
            }

            // Drop the debug-table entry of the now-unused slot so MixinExtras sees one candidate.
            method.localVariables.removeIf(local -> local.index == chosen);

            System.out.println("[Forbric] compat-shape: " + FOG_RENDERER + " setupFog merged local slot "
                    + chosenSlot + " into " + loopSlot + " (" + rewritten + " access(es)); one FogEnvironment local left");
        }
    }
    private static final String SCREEN_EFFECT = "net/minecraft/client/renderer/ScreenEffectRenderer";
    private static final String BLOCK_STATE = "Lnet/minecraft/world/level/block/state/BlockState;";

    /**
     * Re-inserts the {@code BlockState} local that NeoForge's patch removed from {@code ScreenEffectRenderer.submit}.
     *
     * <p>Vanilla declares {@code BlockState blockState = getViewBlockingState(player)} and passes it to
     * {@code submitBlockSprite}. The patch replaces it with {@code var overlay = getViewBlockingStateAndPos(player)}
     * (a {@code Pair<BlockState, BlockPos>}), so a mod's {@code @Local BlockState} at the {@code submitBlockSprite}
     * call has no candidate at all - measured 2026-11-22 on puzzleslib, which is why the client died before the world.
     *
     * <p>This inserts, immediately before that call, a store of {@code overlay.getLeft()} into a fresh local of type
     * BlockState and registers it in the debug table for that instruction range. Frames are recomputed by Mixin's
     * writer afterwards.
     */
    private void restoreScreenEffectBlockState(ClassNode targetClass) {
        if (targetClass.methods == null) {
            return;
        }

        for (MethodNode method : targetClass.methods) {
            if (!"submit".equals(method.name)) {
                continue;
            }

            System.out.println("[Forbric] diagnose screenEffect method=" + method.name + method.desc
                    + " locals=" + (method.localVariables == null ? "null" : String.valueOf(method.localVariables.size())));

            if (method.localVariables != null) {
                for (var local : method.localVariables) {
                    System.out.println("[Forbric] diagnose screenEffect   name=" + local.name
                            + " desc=" + local.desc + " index=" + local.index);
                }
            }

            if (method.localVariables == null || method.instructions == null) {
                continue;
            }

            int pairSlot = -1;

            for (var local : method.localVariables) {
                if (local.desc != null && local.desc.startsWith("Lorg/apache/commons/lang3/tuple/Pair;")) {
                    pairSlot = local.index;
                }
            }

            if (pairSlot < 0) {
                continue;
            }

            MethodInsnNode anchor = null;

            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode call
                        && SCREEN_EFFECT.equals(call.owner)
                        && "submitBlockSprite".equals(call.name)) {
                    anchor = call;
                    break;
                }
            }

            if (anchor == null) {
                continue;
            }

            int newSlot = method.maxLocals;
            method.maxLocals += 1;

            LabelNode start = new LabelNode();
            LabelNode end = new LabelNode();

            InsnList inserted = new InsnList();
            inserted.add(start);
            inserted.add(new VarInsnNode(org.objectweb.asm.Opcodes.ALOAD, pairSlot));
            inserted.add(new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEVIRTUAL,
                    "org/apache/commons/lang3/tuple/Pair", "getLeft", "()Ljava/lang/Object;", false));
            inserted.add(new TypeInsnNode(org.objectweb.asm.Opcodes.CHECKCAST, "net/minecraft/world/level/block/state/BlockState"));
            inserted.add(new VarInsnNode(org.objectweb.asm.Opcodes.ASTORE, newSlot));
            inserted.add(end);

            method.instructions.insertBefore(anchor, inserted);
            method.localVariables.add(new org.objectweb.asm.tree.LocalVariableNode("blockState", BLOCK_STATE, null, start, end, newSlot));

            System.out.println("[Forbric] compat-shape: " + SCREEN_EFFECT + " submit restored a BlockState local at slot "
                    + newSlot + " (NeoForge's Patch replaced it with a Pair)");
        }
    }
}
