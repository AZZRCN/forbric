package dev.forbric.platform.neoforge.fabric;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import net.minecraft.data.DataGenerator;
import net.neoforged.neoforge.data.event.GatherDataEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

/**
 * Host bridge from NeoForge's per-mod {@link GatherDataEvent} to Fabric's
 * {@code fabric-datagen} entrypoint contract.
 *
 * <p>NeoForge's datagen path is
 * {@code DataServer -> net.minecraft.data.Main -> DatagenModLoader.begin -> GatherDataEvent}.
 * It never runs the normal P09/P10 lifecycle, so the ordinary Fabric entrypoint dispatcher cannot
 * be reused. This bridge resolves the Fabric handle for the event's FML mod, loads the datagen
 * helper from the Fabric class loader, and asks it to run only that mod's entrypoints against the
 * host-selected output path and registry lookup.
 *
 * <p>The module remains the owner of Fabric's provider contract. This class contains no provider
 * or mod names; everything is derived from the event container and the discovered Fabric handle.
 */
public final class FabricDataGenBridge {
    private static final Logger LOGGER = LogManager.getLogger("forbric-datagen");
    private static final String FABRIC_DATAGEN = "fabric-datagen";
    private static final String HELPER = "net.fabricmc.fabric.impl.datagen.FabricDataGenHelper";

    private FabricDataGenBridge() {
    }

    public static void onServerGatherData(GatherDataEvent.Server event) {
        run(event);
    }

    public static void onClientGatherData(GatherDataEvent.Client event) {
        run(event);
    }

    private static void run(GatherDataEvent event) {
        FabricCompatRuntime runtime = FabricCompatRuntime.instance();
        if (runtime == null) {
            LOGGER.warn("No Fabric compatibility runtime is installed; datagen event for {} is left untouched",
                    event.getModContainer().getModId());
            return;
        }

        String fmlId = event.getModContainer().getModId();
        Optional<FabricModHandle> handle = findHandle(runtime, fmlId);
        if (handle.isEmpty() || handle.get().entrypoints(FABRIC_DATAGEN).isEmpty()) {
            return; // Not a Fabric mod, or a Fabric mod with no datagen entrypoint.
        }

        FabricModHandle fabricHandle = handle.get();
        Optional<ClassLoader> loader = runtime.modClassLoader();
        if (loader.isEmpty()) {
            throw new IllegalStateException("Fabric datagen entrypoint for " + fabricHandle.id()
                    + " cannot be loaded: the Forbric runtime has no Fabric mod class loader");
        }

        Optional<ModContainer> fabricMod = FabricLoader.getInstance().getModContainer(fabricHandle.id());
        if (fabricMod.isEmpty()) {
            throw new IllegalStateException("Fabric datagen entrypoint for " + fabricHandle.id()
                    + " has no Fabric ModContainer in the installed shim");
        }

        Path outputDir = event.getGenerator().getPackOutput().getOutputFolder();
        try {
            Class<?> helper = Class.forName(HELPER, true, loader.get());
            Class<?> modContainerType = Class.forName("net.fabricmc.loader.api.ModContainer", true, loader.get());
            Method runFor = helper.getMethod("runFor", modContainerType, Path.class, CompletableFuture.class, DataGenerator.class);
            runFor.invoke(null, fabricMod.get(), outputDir, event.getLookupProvider(), event.getGenerator());
            LOGGER.info("Forbric ran fabric-datagen for {} -> {} (entrypoints={})",
                    fabricHandle.id(), outputDir, fabricHandle.entrypoints(FABRIC_DATAGEN));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new RuntimeException("Forbric datagen failed for " + fabricHandle.id(), cause);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Forbric datagen bridge could not invoke " + HELPER
                    + " for " + fabricHandle.id(), e);
        }
    }

    /**
     * FML normalises some synthetic Fabric mod ids (for example hyphen to underscore) while the
     * Fabric handle keeps the metadata id. Match both forms, but never by substring.
     */
    private static Optional<FabricModHandle> findHandle(FabricCompatRuntime runtime, String fmlId) {
        Optional<FabricModHandle> exact = runtime.mod(fmlId);
        if (exact.isPresent()) {
            return exact;
        }

        String normalized = fmlId.replace('_', '-');
        for (FabricModHandle candidate : runtime.mods()) {
            if (candidate.id().equalsIgnoreCase(normalized)
                    || candidate.id().replace('-', '_').equalsIgnoreCase(fmlId)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
