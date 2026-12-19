package dev.forbric.seed;

import java.util.List;
import java.util.Map;

import dev.forbric.core.Framework;

/**
 * 种子数据集的结构化期望（文件名、记录数、状态分布、§3.2 锚点与模块清单）。
 *
 * <p>把“期望值”放在 main 侧而不是测试类里，是为了让自检只负责断言，
 * 同时让后续的记录仓库/报告工具可以复用同一份清单检测漂移。
 *
 * <p>这里的所有数字都是刻意写死的：数据集一旦变化，{@code SeedDataCheck}
 * 必须同步更新，否则构建失败——这正是防止静默漂移的手段。
 */
public final class SeedCatalog {

    /** 基线文档在工作区根下的相对路径；它是唯一允许作为“非源码”证据路径的文件。 */
    public static final String BASELINE_DOCUMENT = "JE26.2-lifecycle-interface-map.md";

    /** 种子数据集目录，相对工作区根。 */
    public static final String SEED_DIRECTORY = "forbric/data/seed";

    /** 记录总数。 */
    public static final int EXPECTED_TOTAL_RECORDS = 148;

    /** 一个种子文件的期望值与状态分布。 */
    public record SeedFile(
            String fileName,
            Framework framework,
            String artifact,
            String version,
            int recordCount,
            StatusCounts statusCounts) {
    }

    /** 一个文件内的状态分布。 */
    public record StatusCounts(
            int nativeCount,
            int approxCount,
            int syntheticCount,
            int unsupportedCount,
            int unknownCount) {

        /** 分布总数，用于校验与 {@link SeedFile#recordCount()} 一致。 */
        public int total() {
            return nativeCount + approxCount + syntheticCount + unsupportedCount + unknownCount;
        }
    }

    /** 一条 §3.2 关键源码锚点的期望身份。 */
    public record Anchor(
            Framework framework,
            String symbol,
            String evidencePath,
            String evidenceLines) {
    }

    /** 五个种子文件及其精确期望值。 */
    public static final List<SeedFile> FILES = List.of(
            new SeedFile("fabric-api.json", Framework.FABRIC_API, "fabric-api", "26.2", 48,
                    new StatusCounts(2, 0, 0, 0, 46)),
            new SeedFile("fabric-loader.json", Framework.FABRIC_LOADER, "fabric-loader", "0.19.5", 25,
                    new StatusCounts(19, 3, 0, 2, 1)),
            new SeedFile("forge.json", Framework.FORGE, "forge", "26.2", 33,
                    new StatusCounts(27, 0, 0, 0, 6)),
            new SeedFile("neoforge.json", Framework.NEOFORGE, "neoforge", "26.2", 22,
                    new StatusCounts(20, 1, 0, 0, 1)),
            new SeedFile("shared-lifecycle.json", Framework.SHARED, "forbric-lifecycle", "26.2", 20,
                    new StatusCounts(0, 0, 20, 0, 0)));

    /** 基线文档 §3.2 的七条关键源码锚点。 */
    public static final List<Anchor> ANCHORS = List.of(
            new Anchor(Framework.FORGE, "net.minecraftforge.fml.core.ModStateProvider",
                    "forge/src/main/java/net/minecraftforge/fml/core/ModStateProvider.java", "47-143"),
            new Anchor(Framework.FORGE, "net.minecraftforge.client.loading.ClientModLoader",
                    "forge/src/main/java/net/minecraftforge/client/loading/ClientModLoader.java", "48-61"),
            new Anchor(Framework.NEOFORGE, "net.neoforged.neoforge.internal.CommonModLoader",
                    "neoforge/src/main/java/net/neoforged/neoforge/internal/CommonModLoader.java", "46-86"),
            new Anchor(Framework.NEOFORGE, "net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent",
                    "fml-11.0.16-src/net/neoforged/fml/event/lifecycle/FMLCommonSetupEvent.java", "12-26"),
            new Anchor(Framework.FABRIC_LOADER, "net.fabricmc.loader.impl.launch.knot.Knot",
                    "fabric-loader/src/main/java/net/fabricmc/loader/impl/launch/knot/Knot.java", "139-160"),
            new Anchor(Framework.FABRIC_LOADER, "net.fabricmc.loader.impl.game.minecraft.Hooks",
                    "fabric-loader/minecraft/src/main/java/net/fabricmc/loader/impl/game/minecraft/Hooks.java", "45-65"),
            new Anchor(Framework.FABRIC_API, "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents",
                    "fabric-api/fabric-lifecycle-events-v1/src/main/java/net/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents.java",
                    "31-78"));

    /** 基线文档 §“Fabric API 模块家族”列出的模块清单（46 项，含 deprecated 项）。 */
    public static final List<String> FABRIC_API_MODULES = List.of(
            "fabric-api-base",
            "fabric-advancement-api-v1",
            "fabric-api-lookup-api-v1",
            "fabric-biome-api-v1",
            "fabric-block-api-v1",
            "fabric-block-getter-api-v2",
            "fabric-client-gametest-api-v1",
            "fabric-command-api-v2",
            "fabric-content-registries-v0",
            "fabric-convention-tags-v2",
            "fabric-crash-report-info-v1",
            "fabric-creative-tab-api-v1",
            "fabric-data-attachment-api-v1",
            "fabric-data-generation-api-v1",
            "fabric-debug-api-v1",
            "fabric-dimensions-v1",
            "fabric-entity-events-v1",
            "fabric-events-interaction-v0",
            "fabric-game-rule-api-v1",
            "fabric-gametest-api-v1",
            "fabric-item-api-v1",
            "fabric-key-mapping-api-v1",
            "fabric-lifecycle-events-v1",
            "fabric-loot-api-v3",
            "fabric-menu-api-v1",
            "fabric-message-api-v1",
            "fabric-model-loading-api-v1",
            "fabric-networking-api-v1",
            "fabric-object-builder-api-v1",
            "fabric-particles-v1",
            "fabric-permission-api-v1",
            "fabric-recipe-api-v1",
            "fabric-registry-sync-v0",
            "fabric-renderer-api-v1",
            "fabric-renderer-indigo",
            "fabric-rendering-fluids-v1",
            "fabric-rendering-v1",
            "fabric-resource-conditions-api-v1",
            "fabric-resource-loader-v1",
            "fabric-screen-api-v1",
            "fabric-serialization-api-v1",
            "fabric-sound-api-v1",
            "fabric-tag-api-v1",
            "fabric-transfer-api-v1",
            "fabric-transitive-access-wideners-v1",
            "fabric-resource-loader-v0");

    /**
     * 跨框架差异记录（必须存在且带非空 compatibilityNote）。
     *
     * <p>键是 {@code framework + "|" + symbol}。
     */
    public static final Map<String, String> DIVERGENCES = Map.of(
            "FABRIC_LOADER|net.fabricmc.loader.api.ObjectShare", "UNSUPPORTED",
            "FABRIC_LOADER|fabric-loader:no-native-mod-load-complete", "UNSUPPORTED",
            "NEOFORGE|net.neoforged.neoforge.internal.RegistrationEvents", "APPROX");

    private SeedCatalog() {
    }
}
