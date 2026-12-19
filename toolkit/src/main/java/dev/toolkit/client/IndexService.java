package dev.toolkit.client;

import dev.toolkit.core.ClassIndex;
import net.minecraft.client.Minecraft;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds the field index off the render thread.
 *
 * <p>The package root is derived from {@code Minecraft}'s own package, and the
 * classes come from the code source that supplies it. The two system properties
 * below are host hints about where the patched game classes live, not lists of
 * classes or fields:
 * <ul>
 *   <li>{@code forbric.bootstrap.gameClasses} - the Forbric launcher's patched-jar
 *       hint (this mod does not require Forbric; it is simply the same generic
 *       host-class source that the launcher already knows);</li>
 *   <li>{@code forbric.host.patchedJar} - the host-lane hint.</li>
 * </ul>
 */
public final class IndexService {

    private static volatile ClassIndex.BuildResult result;
    private static volatile ClassIndex.Discovery discovery;
    private static volatile boolean building;
    private static volatile String error = "";
    private static volatile long startedAt;

    private IndexService() {}

    public static void ensureBuilding() {
        if (result != null || building) {
            return;
        }
        synchronized (IndexService.class) {
            if (result != null || building) {
                return;
            }
            building = true;
            startedAt = System.currentTimeMillis();
            Thread thread = new Thread(IndexService::build, "toolkit-index");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static void build() {
        try {
            List<Path> jars = new ArrayList<>();
            for (String property : new String[]{"forbric.bootstrap.gameClasses", "forbric.host.patchedJar"}) {
                String value = System.getProperty(property, "");
                for (String piece : value.split(";")) {
                    if (!piece.isBlank()) {
                        jars.add(Path.of(piece.trim()));
                    }
                }
            }
            ClassLoader loader = Minecraft.class.getClassLoader();
            List<String> roots = List.of(ClassIndex.packageRootOf(Minecraft.class));
            List<Class<?>> anchors = List.of(Minecraft.class);
            // One discovery, two passes: the field index (loads classes) and the
            // field-reference index (reads the same classes' bytes). The reference
            // pass is what makes "who reads this field" static instead of live.
            ClassIndex.Discovery discovered = ClassIndex.discover(loader, roots, anchors, jars);
            discovery = discovered;
            ClassIndex.BuildResult built = ClassIndex.build(discovered, loader, anchors);
            result = built;
            System.out.println("[ToolkitIndex] classes=" + built.classCount()
                    + " fields=" + built.fieldCount()
                    + " loadFailures=" + built.loadFailures()
                    + " sources=" + built.sources()
                    + " in " + (System.currentTimeMillis() - startedAt) + "ms");
            if (!"false".equalsIgnoreCase(System.getProperty("toolkit.refs.scan", "true"))) {
                long budget = Long.getLong("toolkit.refs.budget.ms", 3500L);
                ProvenanceService.build(loader, discovered.classNames(), budget);
            }
        } catch (Throwable failure) {
            error = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            System.out.println("[ToolkitIndex] FAILED " + error);
        } finally {
            building = false;
        }
    }

    public static ClassIndex index() {
        ClassIndex.BuildResult current = result;
        return current == null ? null : current.index();
    }

    /**
     * The discovered class-name set, shared with the surgery picker so it browses
     * the same 9,873 classes as the field index rather than a second guess.
     */
    public static ClassIndex.Discovery discovery() {
        return discovery;
    }

    public static String status() {
        ClassIndex.BuildResult current = result;
        if (current != null) {
            return I18n.s("toolkit.index.status", current.classCount(), current.fieldCount());
        }
        if (!error.isEmpty()) {
            return I18n.s("toolkit.index.failed", error);
        }
        return I18n.s(building ? "toolkit.index.building" : "toolkit.index.notstarted");
    }
}
