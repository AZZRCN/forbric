package dev.toolkit.client;

import dev.toolkit.core.ClassIndex;
import net.minecraft.client.Minecraft;

import java.util.List;

/**
 * Offline check that the search index really discovers the game's own classes
 * from the game class source (no game window, no world). Run with
 * {@code gradlew indexProbe}.
 */
public final class IndexProbe {

    private IndexProbe() {}

    public static void main(String[] args) {
        long started = System.currentTimeMillis();
        ClassIndex.BuildResult result = ClassIndex.build(
                Minecraft.class.getClassLoader(),
                List.of(ClassIndex.packageRootOf(Minecraft.class)),
                List.of(Minecraft.class),
                List.of());
        System.out.println("[IndexProbe] classes=" + result.classCount()
                + " fields=" + result.fieldCount()
                + " loadFailures=" + result.loadFailures()
                + " sources=" + result.sources()
                + " ms=" + (System.currentTimeMillis() - started));
        List<ClassIndex.FieldHit> named = result.index().byNameContains("destroySpeed", 20);
        System.out.println("[IndexProbe] name~destroySpeed hits=" + named.size());
        for (ClassIndex.FieldHit hit : named) {
            System.out.println("[IndexProbe]   " + hit.display());
        }
        List<ClassIndex.FieldHit> floats = result.index().byType("float", 2000);
        System.out.println("[IndexProbe] type=float hits=" + floats.size());
        try {
            Class<?> inner = Class.forName("net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase");
            System.out.println("[IndexProbe] direct class=" + inner.getName());
            for (java.lang.reflect.Field field : inner.getDeclaredFields()) {
                if (field.getName().toLowerCase().contains("destroy")) {
                    System.out.println("[IndexProbe] direct field=" + field.getName() + " type=" + field.getType());
                }
            }
        } catch (Throwable failure) {
            System.out.println("[IndexProbe] direct lookup failed: " + failure);
        }
        System.out.println("[IndexProbe] float hits sample:");
        for (int i = 0; i < Math.min(10, floats.size()); i++) {
            System.out.println("[IndexProbe]   " + floats.get(i).display());
        }
        boolean found = named.stream().anyMatch(hit -> hit.fieldName().equals("destroySpeed")
                && hit.className().endsWith("BlockStateBase"));
        if (!found) {
            System.out.println("[IndexProbe] FAIL: BlockBehaviour$BlockStateBase#destroySpeed not indexed");
            System.exit(2);
        }
        System.out.println("[IndexProbe] PASS");
    }
}
