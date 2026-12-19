package dev.forbric.bootstrap;

import java.util.Map;
import java.util.Set;

import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

/**
 * Applies the access widening for the four Minecraft fields NeoForge's own coremods require to stay
 * <b>private</b> - and does it <b>after</b> those coremods have run.
 *
 * <h2>The conflict this exists for</h2>
 * {@code neoforge/coremods/.../NeoForgeCoreMod} registers
 * {@code ReplaceFieldWithGetterAccess} for exactly four members:
 *
 * <pre>
 *   net.minecraft.world.level.biome.Biome.climateSettings        (and .specialEffects)
 *   net.minecraft.world.level.levelgen.structure.Structure.settings
 *   net.minecraft.world.level.block.FlowerPotBlock.potted
 * </pre>
 *
 * and {@code ReplaceFieldWithGetterAccess.redirectFieldToMethod} begins with
 * {@code if (!Modifier.isPrivate(foundField.access) || Modifier.isStatic(foundField.access)) throw new
 * IllegalStateException("Field " + fieldName + " ... is not private and an instance field")} - a hard
 * assumption with no escape hatch.
 *
 * <p>A Fabric access widener says the opposite: {@code accessible field Biome climateSettings} makes
 * that field public. Forbric used to translate that directive straight into
 * {@code META-INF/accesstransformer.cfg}, and NeoForge's {@code access_transformer} processor runs
 * <b>before</b> the coremods, so the coremod saw a public field and aborted the launch:
 *
 * <pre>
 *   IllegalStateException: Field climateSettings in net/minecraft/world/level/biome/Biome is not
 *   private and an instance field
 *   -&gt; ExceptionInInitializerError -&gt; NoClassDefFoundError: FixedBiomeSource
 *   -&gt; BuiltInRegistries.createContents -&gt; startup failure
 * </pre>
 *
 * (Measured 2026-10-23 while landing {@code fabric-biome-api-v1}; see
 * {@code probe/evidence/R3-BIOME-AT-VS-COREMOD-2026-10-23.md}.)
 *
 * <h2>The resolution, and why it is not a fake fix</h2>
 * The directive is <b>not</b> dropped: {@code AccessTransformerEmitter} omits those members from the
 * AT file (it must, or the coremod throws), and this processor sets them public immediately
 * afterwards. Both contracts then hold: the coremod rewrites {@code Biome}'s own internal reads into
 * its getter, and the field is public for the module that declared the widener - so
 * {@code BiomeModificationContextImpl}'s {@code biome.climateSettings = ...} really works instead of
 * throwing {@code IllegalAccessError} on first use.
 *
 * <p>Ordering is declared, not assumed: {@link #runsAfter()} names the three coremod processors, and
 * every widening this processor applies is printed, so a launch log shows whether it ran and what it
 * changed.
 *
 * <p><b>The table is duplicated</b> in {@code AccessTransformerEmitter} (game layer, which decides
 * what to omit) and here (bootstrap loader, which decides what to widen), because those two classes
 * are loaded by different loaders and cannot share a static. A drift between them is visible rather
 * than silent: the emitter logs {@code DEFERRED} for each omitted line and this processor logs each
 * widening it applies.
 */
public final class CoremodDeferredWidening implements ClassProcessor {

    private static final ProcessorName NAME = new ProcessorName("forbric", "coremod_deferred_widening");

    /**
     * Owner (dotted) -&gt; field name -&gt; whether the widener also asked for {@code mutable}, i.e.
     * whether {@code ACC_FINAL} must be cleared. Measured from the access wideners in this tree:
     * {@code fabric-biome-api-v1.classtweaker} declares BOTH {@code accessible} and {@code mutable}
     * for {@code Biome.climateSettings}, and no widener in the tree names the other three.
     */
    private static final Map<String, Map<String, Boolean>> DEFERRED = Map.of(
            "net.minecraft.world.level.biome.Biome",
            Map.of("climateSettings", true, "specialEffects", false),
            "net.minecraft.world.level.levelgen.structure.Structure",
            Map.of("settings", false),
            "net.minecraft.world.level.block.FlowerPotBlock",
            Map.of("potted", false));

    private static final Set<ProcessorName> AFTER = Set.of(
            new ProcessorName("neoforge.coremods", "field_to_getter.net.minecraft.world.level.biome.biome"),
            new ProcessorName("neoforge.coremods", "field_to_getter.net.minecraft.world.level.levelgen.structure.structure"),
            new ProcessorName("neoforge.coremods", "field_to_getter.net.minecraft.world.level.block.flowerpotblock"));

    @Override
    public ProcessorName name() {
        return NAME;
    }

    @Override
    public Set<ProcessorName> runsAfter() {
        return AFTER;
    }

    @Override
    public boolean handlesClass(SelectionContext context) {
        return !context.empty() && DEFERRED.containsKey(context.type().getClassName());
    }

    @Override
    public ComputeFlags processClass(TransformationContext context) {
        Map<String, Boolean> fields = DEFERRED.get(context.type().getClassName());

        if (fields == null) {
            return ComputeFlags.NO_REWRITE;
        }

        ClassNode node = context.node();
        boolean changed = false;

        for (FieldNode field : node.fields) {
            Boolean clearFinal = fields.get(field.name);

            if (clearFinal == null) {
                continue;
            }

            int before = field.access;
            field.access = (field.access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;

            if (clearFinal) {
                field.access &= ~Opcodes.ACC_FINAL;
            }

            if (field.access != before) {
                changed = true;
            }

            Trace.shim("coremod-deferred widening " + context.type().getClassName() + "." + field.name
                    + " flags " + Integer.toHexString(before) + " -> " + Integer.toHexString(field.access)
                    + " (applied AFTER neoforge.coremods:field_to_getter, which requires it private)");
        }

        return changed ? ComputeFlags.SIMPLE_REWRITE : ComputeFlags.NO_REWRITE;
    }

    @Override
    public String toString() {
        return "forbric coremod-deferred widening (" + NAME + ")";
    }
}
