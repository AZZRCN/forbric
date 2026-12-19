package dev.faststartup.pool;

import dev.faststartup.FastStartupConfig;
import dev.faststartup.util.FLog;
import net.neoforged.fml.loading.FMLConfig;

/**
 * Lever 3, honestly: right-sized background pools.
 *
 * <p>What the code can do through a supported seam:
 * <ul>
 *   <li>Minecraft's own background executor size is read from the
 *       {@code max.bg.threads} system property when
 *       {@code net.minecraft.util.Util} initialises. Setting it before that
 *       class initialises is the documented seam. We set it to
 *       {@code cores - 1} only when the launcher did not already set it.</li>
 * </ul>
 *
 * <p>What it cannot do: FML's {@code maxThreads} lives in {@code fml.toml},
 * which FML reads and rewrites itself before any mod exists; the scan pool and
 * the {@code ForkJoinPool} for parallel mod loading are constructed during
 * discovery, before the first mod constructor runs. There is no supported
 * runtime seam to resize an already-created pool, and writing {@code fml.toml}
 * would both modify a game file and still not resize the existing pool. This
 * class therefore reports those values instead of pretending to change them.
 */
public final class PoolTuning {

    private PoolTuning() {}

    public static void configure() {
        try {
            int cores = FastStartupConfig.cores();
            int target = Math.max(1, cores - 1);
            String existing = System.getProperty("max.bg.threads");
            if (!FastStartupConfig.poolsEnabled()) {
                FLog.marker("POOLS", "enabled=false cores=" + cores + " note=disabled-by-property");
                return;
            }
            if (existing == null) {
                System.setProperty("max.bg.threads", Integer.toString(target));
                FLog.marker("POOLS", "enabled=true cores=" + cores + " set=max.bg.threads target=" + target
                        + " note=MC-uses-cores-1-by-default-too");
            } else {
                FLog.marker("POOLS", "enabled=true cores=" + cores + " kept=max.bg.threads value=" + existing
                        + " target=" + target + " note=launcher-already-set-it");
            }
            // This is a read, not a write: FMLConfig.updateConfig would rewrite
            // fml.toml and does not resize the pools that already exist.
            int fmlMax = FMLConfig.getIntConfigValue(FMLConfig.ConfigValue.MAX_THREADS);
            FLog.marker("POOLS_FML", "maxThreads=" + fmlMax
                    + " scanPool=" + Math.max(1, fmlMax - 1)
                    + " resizeSeam=none"
                    + " note=created-during-discovery-before-any-mod-constructor");
        } catch (Throwable t) {
            FLog.warn("pool configuration skipped: " + t.getClass().getSimpleName());
        }
    }
}
