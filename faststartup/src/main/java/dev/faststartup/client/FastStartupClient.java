package dev.faststartup.client;

import com.mojang.brigadier.CommandDispatcher;
import dev.faststartup.FastStartupConfig;
import dev.faststartup.StartupController;
import dev.faststartup.StartupMetrics;
import dev.faststartup.cds.CdsSupport;
import dev.faststartup.util.FLog;
import dev.faststartup.util.Uptime;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client-only wiring: the milestone stop, the pool diagnostic and the
 * {@code /faststartup} command. Everything here is loaded only when
 * {@code FMLEnvironment.getDist()} is CLIENT, so a dedicated server never
 * touches a client class.
 */
public final class FastStartupClient {

    private static boolean firstTick = true;
    private static boolean poolDiagnosticsLogged = false;

    private FastStartupClient() {}

    public static void init(IEventBus modBus) {
        NeoForge.EVENT_BUS.addListener(FastStartupClient::onRegisterClientCommands);
        NeoForge.EVENT_BUS.addListener(FastStartupClient::onClientTick);
        FLog.info("client listeners registered");
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        try {
            StartupController controller = StartupController.get();
            if (controller == null) {
                return;
            }
            if (firstTick) {
                firstTick = false;
                controller.onClientReady();
                logPoolDiagnostics();
                FLog.marker("READY", "milestone=first-client-tick uptimeMs=" + Uptime.nowMs()
                        + " " + controller.statusLine());
            } else {
                controller.onClientTick();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void logPoolDiagnostics() {
        if (poolDiagnosticsLogged) {
            return;
        }
        poolDiagnosticsLogged = true;
        try {
            int max = Util.maxAllowedExecutorThreads();
            int parallelism = -1;
            try {
                Object service = Util.backgroundExecutor().service();
                Method getParallelism = service.getClass().getMethod("getParallelism");
                parallelism = (Integer) getParallelism.invoke(service);
            } catch (Throwable ignored) {
            }
            int modLoadingThreads = countThreads("modloading-worker-");
            int scanThreads = countThreads("background-scan-handler-");
            FLog.marker("POOLS_MC", "cores=" + FastStartupConfig.cores()
                    + " maxAllowedExecutorThreads=" + max
                    + " backgroundExecutorParallelism=" + parallelism
                    + " modloadingWorkerThreads=" + modLoadingThreads
                    + " backgroundScanThreads=" + scanThreads
                    + " maxBgThreadsProperty=" + System.getProperty("max.bg.threads")
                    + " note=vanilla-already-uses-cores-1;fml-pools-created-before-mods");
        } catch (Throwable t) {
            FLog.warn("pool diagnostics unavailable: " + t.getClass().getSimpleName());
        }
    }

    private static int countThreads(String prefix) {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    private static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        try {
            CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
            dispatcher.register(Commands.literal("faststartup")
                    .executes(ctx -> status(ctx.getSource()))
                    .then(Commands.literal("status").executes(ctx -> status(ctx.getSource())))
                    .then(Commands.literal("pools").executes(ctx -> pools(ctx.getSource())))
                    .then(Commands.literal("cds").executes(ctx -> cds(ctx.getSource())))
                    .then(Commands.literal("canary").executes(ctx -> canary(ctx.getSource()))));
            FLog.info("client command /faststartup registered");
        } catch (Throwable t) {
            FLog.warn("client command registration failed: " + t.getClass().getSimpleName());
        }
    }

    private static int status(CommandSourceStack source) {
        StartupController controller = StartupController.get();
        String line = controller == null ? "not-started" : controller.statusLine();
        say(source, line);
        FLog.marker("STATUS", "trigger=command uptimeMs=" + Uptime.nowMs() + " " + line);
        return 1;
    }

    private static int pools(CommandSourceStack source) {
        try {
            int max = Util.maxAllowedExecutorThreads();
            int parallelism = -1;
            try {
                Object service = Util.backgroundExecutor().service();
                parallelism = (Integer) service.getClass().getMethod("getParallelism").invoke(service);
            } catch (Throwable ignored) {
            }
            String line = "cores=" + FastStartupConfig.cores()
                    + " mcMaxAllowed=" + max
                    + " mcBackgroundParallelism=" + parallelism
                    + " maxBgThreads=" + System.getProperty("max.bg.threads")
                    + " modloadingWorkerThreads=" + countThreads("modloading-worker-")
                    + " scanThreads=" + countThreads("background-scan-handler-");
            say(source, line);
            FLog.marker("POOLS_STATUS", line + " note=FML-pools-have-no-runtime-resize-seam");
        } catch (Throwable t) {
            say(source, "pool diagnostics unavailable: " + t.getClass().getSimpleName());
        }
        return 1;
    }

    private static int cds(CommandSourceStack source) {
        try {
            Path gameDir = FMLPaths.GAMEDIR.get();
            Path archive = CdsSupport.defaultArchivePath(gameDir);
            CdsSupport.Plan plan = CdsSupport.buildPlan(archive);
            List<String> lines = new ArrayList<>();
            lines.add("FastStartup AppCDS plan (nothing was written or changed):");
            lines.add("1) one-time generate, run the game once with:");
            lines.add(plan.generateCommandLine());
            lines.add("2) add this JVM argument to the same launcher profile afterwards:");
            lines.add(plan.useJvmArg());
            lines.add("archive=" + plan.archive() + " exactArgv=" + plan.exactArgv());
            for (String line : lines) {
                FLog.marker("CDS_PLAN", line);
            }
            for (String line : lines) {
                say(source, line);
            }
            return 1;
        } catch (Throwable t) {
            say(source, "CDS plan unavailable: " + t.getClass().getSimpleName());
            return 0;
        }
    }

    private static int canary(CommandSourceStack source) {
        try {
            String line = "warmPhaseSawCanaryInitialised=" + StartupMetrics.warmCanaryInitialised
                    + " currentCanaryInitialised=" + dev.faststartup.probe.CanaryState.initialised;
            say(source, line);
            FLog.marker("CANARY_STATUS", line + " trigger=command");
        } catch (Throwable t) {
            say(source, "canary status unavailable: " + t.getClass().getSimpleName());
        }
        return 1;
    }

    private static void say(CommandSourceStack source, String message) {
        try {
            source.sendSuccess(() -> Component.literal("[FastStartup] " + message), false);
        } catch (Throwable ignored) {
        }
    }
}
