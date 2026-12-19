package dev.toolkit.client;

import dev.toolkit.core.ClassIndex;
import dev.toolkit.core.provenance.FieldReferences;
import dev.toolkit.core.provenance.ImpactModel;
import net.minecraft.client.Minecraft;

import java.util.List;

/**
 * Offline measurement of the provenance layer against the real game classes:
 * builds the field index and the static field-reference index without starting a
 * client, prints their measured times, and shows one real field's readers plus
 * its derived impact. Run with {@code gradlew provenanceProbe}.
 *
 * <p>This is the measurement used before the in-game run; the in-game
 * {@code [ToolkitRefs]} line is the same pass with the launcher's classpath.
 */
public final class ProvenanceProbe {

    private ProvenanceProbe() {}

    public static void main(String[] args) throws Exception {
        ClassLoader loader = Minecraft.class.getClassLoader();
        List<String> roots = List.of(ClassIndex.packageRootOf(Minecraft.class));
        List<Class<?>> anchors = List.of(Minecraft.class);

        long t0 = System.currentTimeMillis();
        ClassIndex.Discovery discovery = ClassIndex.discover(loader, roots, anchors, List.of());
        ClassIndex.BuildResult fields = ClassIndex.build(discovery, loader, anchors);
        long fieldMillis = System.currentTimeMillis() - t0;
        System.out.println("[ProvenanceProbe] fields classes=" + fields.classCount()
                + " fields=" + fields.fieldCount() + " failures=" + fields.loadFailures()
                + " in " + fieldMillis + "ms; discovered=" + discovery.classNames().size()
                + " sources=" + discovery.sources());

        long t1 = System.currentTimeMillis();
        FieldReferences.Index refs = FieldReferences.scan(loader, discovery.classNames(),
                Long.getLong("toolkit.refs.budget.ms", 3500L), update -> { });
        long scanMillis = System.currentTimeMillis() - t1;
        System.out.println("[ProvenanceProbe] refs classes=" + refs.classCount()
                + " scanned=" + refs.classesScanned()
                + " refs=" + refs.refCount()
                + " fieldsWithRefs=" + refs.fieldsWithReaders()
                + " methods=" + refs.readerMethods()
                + " missing=" + refs.missingClasses()
                + " failures=" + refs.parseFailures()
                + " complete=" + refs.complete()
                + (refs.reason().isBlank() ? "" : " truncated={" + refs.reason() + "}")
                + " in " + scanMillis + "ms (index-reported " + refs.millis() + "ms)");

        ClassIndex.FieldHit hit = fields.index().byNameContains("destroySpeed", 200).stream()
                .filter(candidate -> candidate.fieldName().equals("destroySpeed")
                        && candidate.className().endsWith("BlockStateBase"))
                .findFirst()
                .orElse(null);
        if (hit == null) {
            System.out.println("[ProvenanceProbe] FAIL: BlockStateBase#destroySpeed not found");
            System.exit(2);
        }
        FieldReferences.FieldReading reading = refs.lookup(hit.className(), hit.fieldName(),
                hit.typeName());
        System.out.println("[ProvenanceProbe] field=" + hit.display());
        System.out.println("[ProvenanceProbe] readers sites=" + reading.readerSites()
                + " methods=" + reading.distinctReaderMethods()
                + " classes=" + reading.readerClasses()
                + " writers=" + reading.writerSites()
                + " complete=" + reading.complete());
        int shown = 0;
        for (FieldReferences.Ref ref : reading.readers()) {
            System.out.println("[ProvenanceProbe]   reader " + ref.label());
            if (++shown >= 10) {
                break;
            }
        }

        for (String[] candidate : new String[][]{
                {"net.minecraft.world.level.Level", "isClientSide", "boolean"},
                {"net.minecraft.world.entity.Entity", "noPhysics", "boolean"},
                {"net.minecraft.world.entity.LivingEntity", "health", "float"},
                {"net.minecraft.client.Minecraft", "player", "net.minecraft.client.player.LocalPlayer"},
                {"net.minecraft.client.Minecraft", "level", "net.minecraft.client.multiplayer.ClientLevel"},
                {"net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase",
                        "destroySpeed", "float"}}) {
            FieldReferences.FieldReading candidateReading = refs.lookup(candidate[0], candidate[1],
                    candidate[2]);
            System.out.println("[ProvenanceProbe] candidate " + candidate[0] + "#" + candidate[1]
                    + " readers=" + candidateReading.readerSites()
                    + " methods=" + candidateReading.distinctReaderMethods()
                    + " classes=" + candidateReading.readerClasses()
                    + " writers=" + candidateReading.writerSites());
        }

        java.lang.reflect.Field declared = Class.forName(hit.className())
                .getDeclaredField(hit.fieldName());
        ImpactModel.Report impact = ImpactModel.derive(ImpactModel.FieldFacts.of(declared),
                new ImpactModel.ReaderFacts(true, reading.complete(), reading.readerSites(),
                        reading.distinctReaderMethods(), reading.readerClasses(), reading.note()),
                ImpactModel.PersistenceFacts.none(), ImpactModel.PatchFacts.none());
        System.out.println("[ProvenanceProbe] " + impact.summary());
        for (ImpactModel.Line line : impact.lines()) {
            System.out.println("[ProvenanceProbe]   " + line.kind() + " " + line.text());
        }

        FieldReferences.FieldReading zero = refs.lookup(hit.className(), "noSuchFieldInTheGame",
                "int");
        System.out.println("[ProvenanceProbe] zero-reader lookup sites=" + zero.readerSites()
                + " complete=" + zero.complete() + " note=" + zero.note());

        boolean ok = reading.readerSites() > 0
                && reading.readerSites() < 100_000
                && zero.readerSites() == 0
                && refs.classCount() > 9000
                && impact.hasUnknown();
        System.out.println("[ProvenanceProbe] " + (ok ? "PASS" : "FAIL"));
        if (!ok) {
            System.exit(2);
        }
    }
}
